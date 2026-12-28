import type { ThreadEvent } from "./types.ts";
import { mkdir, readFile, appendFile } from "node:fs/promises";
import { dirname } from "node:path";

export interface SessionEventRecord<E extends { type: string } = ThreadEvent> {
  readonly sequence: number;
  readonly timestamp: number;
  readonly event: E;
}

export type SessionReducer<E extends { type: string }, S> = (
  state: S,
  record: SessionEventRecord<E>,
) => S;

export interface SessionEventPersistence<
  E extends { type: string } = ThreadEvent,
> {
  append(record: SessionEventRecord<E>): Promise<void>;
  read(): Promise<readonly SessionEventRecord<E>[]>;
}

function validateRecord<E extends { type: string }>(
  value: unknown,
  expected: number,
  label: string,
): SessionEventRecord<E> {
  if (!value || typeof value !== "object" || Array.isArray(value))
    throw Error(`invalid session event record at ${label}`);
  const record = value as Partial<SessionEventRecord<E>>;
  if (
    !Number.isSafeInteger(record.sequence) ||
    record.sequence !== expected ||
    !Number.isFinite(record.timestamp) ||
    !record.event ||
    typeof record.event !== "object" ||
    typeof record.event.type !== "string"
  )
    throw Error(`invalid session event sequence at ${label}`);
  return structuredClone(record as SessionEventRecord<E>);
}

/** A narrow JSONL provider. It is opt-in and separate from rollout JSONL. */
export class JsonlSessionEventStore<
  E extends { type: string } = ThreadEvent,
> implements SessionEventPersistence<E> {
  readonly #path: string;

  constructor(path: string) {
    this.#path = path;
  }

  async append(record: SessionEventRecord<E>): Promise<void> {
    const current = await this.read();
    const checked = validateRecord(record, current.length + 1, "append");
    await mkdir(dirname(this.#path), { recursive: true, mode: 0o700 });
    await appendFile(this.#path, JSON.stringify(checked) + "\n", {
      encoding: "utf8",
      mode: 0o600,
    });
  }

  async read(): Promise<readonly SessionEventRecord<E>[]> {
    let source = "";
    try {
      source = await readFile(this.#path, "utf8");
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
      return [];
    }
    const rows = source.split(/\r?\n/).filter((line) => line.trim());
    return rows.map((line, index) => {
      let value: unknown;
      try {
        value = JSON.parse(line);
      } catch {
        throw Error(`invalid session event JSON at line ${index + 1}`);
      }
      return validateRecord<E>(value, index + 1, `line ${index + 1}`);
    });
  }
}

/** In-memory append-only records for a thread. Persistence remains History's job. */
export class SessionEventLog<E extends { type: string } = ThreadEvent> {
  readonly #records: SessionEventRecord<E>[] = [];

  constructor(records: readonly SessionEventRecord<E>[] = []) {
    for (const record of records) this.appendRecord(record);
  }

  append(event: E, timestamp = Date.now()): SessionEventRecord<E> {
    const record = {
      sequence: this.#records.length + 1,
      timestamp,
      event: structuredClone(event),
    } satisfies SessionEventRecord<E>;
    this.#records.push(record);
    return structuredClone(record);
  }

  get size(): number {
    return this.#records.length;
  }

  appendRecord(record: SessionEventRecord<E>): void {
    if (
      !Number.isSafeInteger(record.sequence) ||
      record.sequence !== this.#records.length + 1 ||
      !Number.isFinite(record.timestamp) ||
      !record.event ||
      typeof record.event.type !== "string"
    )
      throw Error("session event sequence is not contiguous");
    this.#records.push(structuredClone(record));
  }

  records(): readonly SessionEventRecord<E>[] {
    return structuredClone(this.#records);
  }

  replay(visitor: (record: SessionEventRecord<E>) => void): void {
    for (const record of this.#records) visitor(structuredClone(record));
  }

  project<S>(
    initial: S,
    reducer: SessionReducer<E, S>,
  ): SessionProjection<E, S> {
    return new SessionProjection(initial, reducer, this.#records);
  }
}

export async function appendPersistedEvent<E extends { type: string }>(
  log: SessionEventLog<E>,
  store: SessionEventPersistence<E>,
  event: E,
  timestamp = Date.now(),
): Promise<SessionEventRecord<E>> {
  const record = {
    sequence: log.size + 1,
    timestamp,
    event: structuredClone(event),
  } satisfies SessionEventRecord<E>;
  await store.append(record);
  log.appendRecord(record);
  return structuredClone(record);
}

export async function restoreSessionEventLog<E extends { type: string }>(
  store: SessionEventPersistence<E>,
): Promise<SessionEventLog<E>> {
  return new SessionEventLog(await store.read());
}

/** A derived view that can be rebuilt entirely from an append-only log. */
export class SessionProjection<
  E extends { type: string } = ThreadEvent,
  S = unknown,
> {
  readonly #initial: S;
  readonly #reducer: SessionReducer<E, S>;
  #state: S;
  #sequence = 0;

  constructor(
    initial: S,
    reducer: SessionReducer<E, S>,
    records: readonly SessionEventRecord<E>[] = [],
  ) {
    this.#initial = structuredClone(initial);
    this.#reducer = reducer;
    this.#state = structuredClone(initial);
    this.rebuild(records);
  }

  apply(record: SessionEventRecord<E>): S {
    if (record.sequence !== this.#sequence + 1)
      throw Error("session projection sequence is not contiguous");
    this.#state = this.#reducer(this.#state, structuredClone(record));
    this.#sequence = record.sequence;
    return this.snapshot();
  }

  rebuild(records: readonly SessionEventRecord<E>[]): S {
    this.#state = structuredClone(this.#initial);
    this.#sequence = 0;
    for (const record of records) this.apply(record);
    return this.snapshot();
  }

  get sequence(): number {
    return this.#sequence;
  }

  snapshot(): S {
    return structuredClone(this.#state);
  }
}
