/**
 * A small typed event bus used by the agent runtime and trusted plugins.
 *
 * The synchronous `emit` path deliberately keeps the existing observer
 * semantics.  The async helpers are for lifecycle hooks that need ordering or
 * a result and are safe to use from the same plugin graph.
 */
export type EventMap = Record<string, unknown>;
export type EventName<M extends EventMap> = keyof M & string;
export type EventListener<T> = (event: T) => unknown | Promise<unknown>;
export type WaterfallListener<T> = (event: T) => T | Promise<T>;
export type BailListener<T, R> = (
  event: T,
) => R | undefined | Promise<R | undefined>;

export class EventBus<M extends EventMap> {
  readonly #listeners = new Map<EventName<M>, Set<EventListener<unknown>>>();

  on<K extends EventName<M>>(
    name: K,
    listener: EventListener<M[K]>,
  ): () => void {
    let listeners = this.#listeners.get(name);
    if (!listeners) {
      listeners = new Set();
      this.#listeners.set(name, listeners);
    }
    const entry = listener as EventListener<unknown>;
    listeners.add(entry);
    return () => listeners.delete(entry);
  }

  /** Fire observers without making the caller wait for a slow plugin. */
  emit<K extends EventName<M>>(name: K, event: M[K]): void {
    for (const listener of this.#listeners.get(name) ?? []) {
      try {
        const result = listener(event);
        if (result)
          void Promise.resolve(result).catch(() =>
            this.#listeners.get(name)?.delete(listener),
          );
      } catch {
        this.#listeners.get(name)?.delete(listener);
      }
    }
  }

  /** Run listeners one after another and preserve registration order. */
  async serial<K extends EventName<M>>(name: K, event: M[K]): Promise<void> {
    for (const listener of [...(this.#listeners.get(name) ?? [])])
      await listener(event);
  }

  /** Run all listeners concurrently and reject if any listener fails. */
  async parallel<K extends EventName<M>>(name: K, event: M[K]): Promise<void> {
    await Promise.all(
      [...(this.#listeners.get(name) ?? [])].map((listener) => listener(event)),
    );
  }

  /** Feed the result of one listener into the next listener. */
  async waterfall<K extends EventName<M>>(name: K, event: M[K]): Promise<M[K]> {
    let current = event;
    for (const listener of [...(this.#listeners.get(name) ?? [])])
      current = await (listener as WaterfallListener<M[K]>)(current);
    return current;
  }

  /** Return the first non-undefined listener result. */
  async bail<K extends EventName<M>, R = unknown>(
    name: K,
    event: M[K],
  ): Promise<R | undefined> {
    for (const listener of [...(this.#listeners.get(name) ?? [])]) {
      const result = await (listener as BailListener<M[K], R>)(event);
      if (result !== undefined) return result;
    }
    return undefined;
  }

  clear(): void {
    this.#listeners.clear();
  }
}
