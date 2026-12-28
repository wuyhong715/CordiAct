import type { ThreadEvent } from "./types.ts";

export interface SessionEventRecord<E extends { type: string } = ThreadEvent> {
  readonly sequence: number;
  readonly timestamp: number;
  readonly event: E;
}

export type SessionReducer<E extends { type: string }, S> = (
  state: S,
  record: SessionEventRecord<E>,
) => S;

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
