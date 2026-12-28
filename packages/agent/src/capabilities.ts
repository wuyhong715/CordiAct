export type CapabilityMap = object;

export type CapabilityDecorator<T> = (provider: T) => T;

/** Scoped provider registry used by the agent and trusted plugins. */
export class CapabilityRegistry<M extends object> {
  readonly #providers = new Map<keyof M & string, M[keyof M]>();

  provide<K extends keyof M & string>(name: K, provider: M[K]): this {
    if (this.#providers.has(name)) throw Error("duplicate capability " + name);
    this.#providers.set(name, provider);
    return this;
  }

  replace<K extends keyof M & string>(name: K, provider: M[K]): M[K] {
    if (!this.#providers.has(name)) throw Error("unknown capability " + name);
    const previous = this.#providers.get(name) as M[K];
    this.#providers.set(name, provider);
    return previous;
  }

  decorate<K extends keyof M & string>(
    name: K,
    decorator: CapabilityDecorator<M[K]>,
  ): () => void {
    const previous = this.get(name);
    this.replace(name, decorator(previous));
    return () => this.replace(name, previous);
  }

  get<K extends keyof M & string>(name: K): M[K] {
    if (!this.#providers.has(name)) throw Error("unknown capability " + name);
    return this.#providers.get(name) as M[K];
  }

  getOr<K extends keyof M & string>(name: K, fallback: () => M[K]): M[K] {
    return this.#providers.has(name) ? this.get(name) : fallback();
  }

  has(name: string): boolean {
    return this.#providers.has(name as keyof M & string);
  }

  replaceExternal(name: string, provider: unknown): () => void {
    if (!this.has(name)) throw Error("unknown capability " + name);
    const key = name as keyof M & string;
    const previous = this.#providers.get(key);
    this.#providers.set(key, provider as M[keyof M]);
    return () => this.#providers.set(key, previous as M[keyof M]);
  }

  decorateExternal(
    name: string,
    decorator: (provider: unknown) => unknown,
  ): () => void {
    if (!this.has(name)) throw Error("unknown capability " + name);
    const key = name as keyof M & string;
    const previous = this.#providers.get(key);
    this.#providers.set(key, decorator(previous as M[keyof M]) as M[keyof M]);
    return () => this.#providers.set(key, previous as M[keyof M]);
  }
}
