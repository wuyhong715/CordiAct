import type { ApprovalRequest } from "./types.ts";

export type ApprovalLifecycleStatus =
  "requested" | "approved" | "denied" | "cancelled" | "expired" | "failed";

export interface ApprovalLifecycleEvent {
  readonly id: string;
  readonly kind: ApprovalRequest["kind"];
  readonly status: ApprovalLifecycleStatus;
  readonly sourceId?: string;
  readonly reason?: string;
  readonly at: number;
}

export type ApprovalLifecycleListener = (event: ApprovalLifecycleEvent) => void;

const terminal = new Set<ApprovalLifecycleStatus>([
  "approved",
  "denied",
  "cancelled",
  "expired",
  "failed",
]);

/** In-memory typed boundary for approval requests and their terminal state. */
export class ApprovalLifecycle {
  readonly #states = new Map<string, ApprovalLifecycleEvent>();
  readonly #history: ApprovalLifecycleEvent[] = [];
  readonly #listeners = new Set<ApprovalLifecycleListener>();

  on(listener: ApprovalLifecycleListener): () => void {
    if (typeof listener !== "function")
      throw Error("invalid approval lifecycle listener");
    this.#listeners.add(listener);
    return () => this.#listeners.delete(listener);
  }

  request(
    id: string,
    request: Pick<ApprovalRequest, "kind" | "sourceId">,
  ): ApprovalLifecycleEvent {
    if (!id || this.#states.has(id)) throw Error("duplicate approval " + id);
    return this.#record(id, request.kind, "requested", request.sourceId);
  }

  transition(
    id: string,
    status: Exclude<ApprovalLifecycleStatus, "requested">,
    reason?: string,
  ): ApprovalLifecycleEvent {
    const current = this.#states.get(id);
    if (!current) throw Error("unknown approval " + id);
    if (terminal.has(current.status)) return current;
    return this.#record(id, current.kind, status, current.sourceId, reason);
  }

  state(id: string) {
    return this.#states.get(id)?.status;
  }

  get(id: string) {
    return this.#states.get(id);
  }

  snapshot() {
    return [...this.#history];
  }

  clear() {
    this.#states.clear();
    this.#history.length = 0;
    this.#listeners.clear();
  }

  #record(
    id: string,
    kind: ApprovalRequest["kind"],
    status: ApprovalLifecycleStatus,
    sourceId?: string,
    reason?: string,
  ) {
    const event: ApprovalLifecycleEvent = {
      id,
      kind,
      status,
      ...(sourceId === undefined ? {} : { sourceId }),
      ...(reason ? { reason } : {}),
      at: Date.now(),
    };
    this.#states.set(id, event);
    this.#history.push(event);
    for (const listener of [...this.#listeners]) {
      try {
        listener(event);
      } catch {
        this.#listeners.delete(listener);
      }
    }
    return event;
  }
}
