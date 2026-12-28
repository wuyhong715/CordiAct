import type { Dict } from "@cordiact/agent";
import type { Connection, Endpoint } from "./connection.ts";

/**
 * A bounded, per-thread notification journal for reconnecting app-server
 * clients. It intentionally lives above the wire and never changes the
 * default Codex notification payloads. Clients opt in through the experimental
 * thread/events/replay method or the eventStream field on thread/resume.
 */
export interface ThreadEventRecord {
  readonly sequence: number;
  readonly emittedAtMs: number;
  readonly method: string;
  readonly params: unknown;
}

export interface ThreadEventPage {
  readonly cursor: number;
  readonly nextCursor: number | null;
  readonly reset: boolean;
  readonly events: readonly ThreadEventRecord[];
}

const MAX_EVENTS = 4096;

function integer(
  value: unknown,
  fallback: number,
  maximum: number,
  minimum = 0,
) {
  if (value == null) return fallback;
  if (
    typeof value !== "number" ||
    !Number.isSafeInteger(value) ||
    value < minimum ||
    value > maximum
  )
    throw Error("invalid event stream cursor or limit");
  return value;
}

export class ThreadEventStream implements Endpoint {
  readonly #endpoint: Endpoint;
  readonly #records: ThreadEventRecord[] = [];
  #sequence = 0;

  constructor(
    endpoint: Endpoint,
    readonly maxEvents = MAX_EVENTS,
  ) {
    if (!Number.isSafeInteger(maxEvents) || maxEvents < 1 || maxEvents > 65_536)
      throw Error("invalid event stream capacity");
    this.#endpoint = endpoint;
  }

  get experimental() {
    return this.#endpoint.experimental;
  }

  notify(method: string, params: unknown) {
    // Internal responses are per-connection and cannot be replayed as thread
    // events. Everything else is safe to journal as an immutable notification
    // snapshot. The wire endpoint still receives the original payload.
    if (
      method !== "serverRequest/resolved" &&
      method !== "thread/events/replayed"
    ) {
      try {
        const snapshot = structuredClone(params);
        this.#records.push({
          sequence: ++this.#sequence,
          emittedAtMs: Date.now(),
          method,
          params: snapshot,
        });
        if (this.#records.length > this.maxEvents) this.#records.shift();
      } catch {
        // A non-JSON observer payload must never prevent the original wire
        // notification from reaching the client.
      }
    }
    this.#endpoint.notify(method, params);
  }

  request(method: string, params: Dict, signal: AbortSignal) {
    return this.#endpoint.request(method, params, signal);
  }

  /** Preserve SessionPool's multiplexing surface when the endpoint is a Channel. */
  attach(rpc: Connection) {
    const endpoint = this.#endpoint as Endpoint & {
      attach?: (rpc: Connection) => void;
    };
    endpoint.attach?.(rpc);
  }

  detach(rpc: Connection) {
    const endpoint = this.#endpoint as Endpoint & {
      detach?: (rpc: Connection) => boolean;
    };
    return endpoint.detach?.(rpc) ?? false;
  }

  get empty() {
    const endpoint = this.#endpoint as Endpoint & { empty?: boolean };
    return endpoint.empty ?? false;
  }

  get multiplexed() {
    return (
      typeof (this.#endpoint as { attach?: unknown }).attach === "function"
    );
  }

  get sequence() {
    return this.#sequence;
  }

  page(cursorValue: unknown = 0, limitValue: unknown = 256): ThreadEventPage {
    const cursor = integer(cursorValue, 0, Number.MAX_SAFE_INTEGER);
    const limit = integer(limitValue, 256, MAX_EVENTS, 1);
    const first = this.#records[0]?.sequence ?? this.#sequence + 1;
    const reset = cursor < first - 1 || cursor > this.#sequence;
    const effective = reset ? first - 1 : cursor;
    const events = this.#records
      .filter((record) => record.sequence > effective)
      .slice(0, limit)
      .map((record) => structuredClone(record));
    const last = events.at(-1)?.sequence ?? effective;
    const next = this.#records.some((record) => record.sequence > last)
      ? last
      : null;
    return { cursor, nextCursor: next, reset, events };
  }

  records() {
    return this.#records.map((record) => structuredClone(record));
  }
}
