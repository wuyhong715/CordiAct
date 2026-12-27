// OpenAI Codex 0.180.0 app-server/src/{fuzzy_file_search,
// request_processors/search}.rs and tui/src/file_search.rs (Apache-2.0).
// File names and highlighting offsets are computed by codex-file-search.
import type { FuzzyFileSearchResult } from "@codex-protocol/FuzzyFileSearchResult";
import type { FuzzyFileSearchResponse } from "@codex-protocol/FuzzyFileSearchResponse";
import { aborted, string, type Agent, type Dict } from "@cordiact/agent";
import { answer, RpcError, type Connection } from "./server/connection.ts";

export type FileMatch = FuzzyFileSearchResult;
type Transport = Agent["state"]["system"];
type Snapshot = { type: "update"; query: string; files: FileMatch[] };
type Event = { type: "ready"; id: number } | Snapshot | { type: "complete" };

export class FileIndex {
  readonly #system: Transport;
  readonly #stop = new AbortController();
  readonly #done: Promise<void>;
  readonly #handle = Promise.withResolvers<number>();
  readonly ready = this.#handle.promise;
  #latest?: string;
  #id?: number;

  constructor(
    system: Transport,
    roots: string[],
    emit: (event: Snapshot | { type: "complete" }) => void,
    failed: (err: unknown) => void,
  ) {
    this.#system = system;
    this.#done = system
      .call<null, Event>(
        "files/watch",
        { roots },
        this.#stop.signal,
        (event) => {
          if (event.type === "ready") {
            this.#id = event.id;
            this.#handle.resolve(event.id);
          } else if (
            this.#latest != null &&
            (event.type === "complete" || event.query === this.#latest)
          ) {
            emit(event);
          }
        },
      )
      .then(() => {
        throw Error("file index closed");
      })
      .catch((e) => {
        if (this.#id == null) this.#handle.reject(e);
        else if (!this.#stop.signal.aborted) failed(e);
      });
  }

  async query(value: string) {
    this.#latest = value;
    const id = await this.ready;
    if (this.#latest !== value) return;
    if (this.#stop.signal.aborted) throw aborted();
    await this.#system.call(
      "files/update",
      { id, query: value },
      this.#stop.signal,
    );
  }

  close() {
    this.#stop.abort();
    return this.#done;
  }
}

function roots(p: Dict) {
  if (!Array.isArray(p.roots)) throw Error("expected search roots");
  return p.roots.map((r) => string(r, "root"));
}

export class Searches {
  readonly #system: Transport;
  readonly #rpc: Connection;
  readonly #indexes = new Map<string, FileIndex>();
  readonly #queries = new Map<string | symbol, AbortController>();

  constructor(system: Transport, rpc: Connection) {
    this.#system = system;
    this.#rpc = rpc;
  }

  search(p: Dict) {
    const query = string(p.query);
    const paths = roots(p);
    const key =
      p.cancellationToken == null ? Symbol() : string(p.cancellationToken);
    this.#queries.get(key)?.abort();
    const cancel = new AbortController();
    this.#queries.set(key, cancel);
    return answer(
      this.#system
        .call<FuzzyFileSearchResponse>(
          "files/search",
          { query, roots: paths },
          cancel.signal,
        )
        .catch((err) => {
          if (!cancel.signal.aborted) throw err;
          return { files: [] };
        })
        .finally(() => {
          if (this.#queries.get(key) === cancel) this.#queries.delete(key);
        }),
    );
  }

  async session(method: string, p: Dict, experimental: boolean) {
    if (!experimental) throw new RpcError(-32600, "requires experimentalApi");
    const sessionId = string(p.sessionId);
    if (!sessionId) throw Error("sessionId must not be empty");
    const previous = this.#indexes.get(sessionId);
    if (method === "fuzzyFileSearch/sessionUpdate") {
      if (!previous) throw Error("file search session not found");
      await previous.query(string(p.query));
    } else if (method === "fuzzyFileSearch/sessionStop") {
      this.#indexes.delete(sessionId);
      await previous?.close();
    } else {
      const index = new FileIndex(
        this.#system,
        roots(p),
        (event) => {
          if (this.#indexes.get(sessionId) !== index) return;
          if (event.type === "complete")
            this.#rpc.notify("fuzzyFileSearch/sessionCompleted", { sessionId });
          else
            this.#rpc.notify("fuzzyFileSearch/sessionUpdated", {
              sessionId,
              query: event.query,
              files: event.files,
            });
        },
        () => {
          if (this.#indexes.get(sessionId) === index)
            this.#indexes.delete(sessionId);
        },
      );
      await index.ready;
      this.#indexes.set(sessionId, index);
      await previous?.close();
    }
    return answer({});
  }

  async close() {
    for (const active of this.#queries.values()) active.abort();
    const closing = [...this.#indexes.values()].map((index) => index.close());
    this.#indexes.clear();
    await Promise.allSettled(closing);
  }
}
