// Port of OpenAI Codex rust-v0.180.0 app-server/src/{thread_state,
// outgoing_message}.rs. Thread lifetime belongs to the listener. Attachments,
// capability opt-outs and pending client RPCs belong to individual connections.
import { aborted, type Dict } from "@cordiact/agent";
import { type Connection, type Endpoint } from "./connection.ts";
import type { Session } from "./session.ts";
import { join } from "node:path";
import { rm } from "node:fs/promises";
import { readState, writeAtomic } from "./managed.ts";

interface Attachment {
  rpc: Connection;
  end: AbortController;
}
interface Pending {
  assign: (peer: Attachment) => void;
}
export class Channel implements Endpoint {
  readonly #peers = new Map<Connection, Attachment>();
  readonly #pending = new Set<Pending>();
  readonly #pool: SessionPool;
  constructor(pool: SessionPool, initial: Connection) {
    this.#pool = pool;
    this.attach(initial);
  }
  get experimental() {
    return [...this.#peers.keys()].some((r) => r.experimental);
  }
  get empty() {
    return !this.#peers.size;
  }
  attach(rpc: Connection) {
    if (this.#peers.has(rpc)) return;
    const peer = { rpc, end: new AbortController() };
    this.#peers.set(rpc, peer);
    for (const task of this.#pending) task.assign(peer);
  }
  detach(rpc: Connection) {
    const peer = this.#peers.get(rpc);
    if (!peer) return false;
    this.#peers.delete(rpc);
    peer.end.abort();
    return true;
  }
  notify(method: string, p: unknown) {
    if (
      method === "thread/status/changed" ||
      method === "thread/readState/changed"
    ) {
      this.#pool.broadcast(method, p);
      return;
    }
    for (const rpc of this.#peers.keys()) {
      if (
        (method === "thread/settings/updated" ||
          method === "thread/queue/changed") &&
        !rpc.experimental
      )
        continue;
      rpc.notify(method, p);
    }
  }
  async request(
    method: string,
    params: Dict,
    signal: AbortSignal,
  ): Promise<Dict> {
    signal.throwIfAborted();
    // A client-provided tool can have external effects and is owned by one
    // peer. Never retry it after losing an answer or broadcast it to observers.
    if (method === "item/tool/call") {
      const peer = this.#peers.values().next().value;
      if (!peer) throw Error("dynamic tool client disconnected");
      return peer.rpc.request(
        method,
        params,
        AbortSignal.any([signal, peer.end.signal]),
      );
    }
    const response = Promise.withResolvers<Dict>();
    const done = new AbortController();
    const cancel = () => response.reject(aborted());
    const task: Pending = {
      assign: ({ rpc, end }) => {
        if (signal.aborted || done.signal.aborted) return;
        const current = AbortSignal.any([signal, done.signal, end.signal]);
        void rpc.request(method, params, current).then(
          (r) => {
            if (!current.aborted) response.resolve(r);
          },
          (error) => {
            // A dropped socket is not a decision. An explicit negative reply is.
            if (!current.aborted && !rpc.closed) response.reject(error);
          },
        );
      },
    };
    signal.addEventListener("abort", cancel, { once: true });
    try {
      this.#pending.add(task);
      for (const peer of this.#peers.values()) task.assign(peer);
      return await response.promise;
    } finally {
      this.#pending.delete(task);
      done.abort();
      signal.removeEventListener("abort", cancel);
    }
  }
}

export class SessionPool {
  readonly sessions = new Map<string, Session>();
  readonly clients = new Set<Connection>();
  readonly #tails = new Map<string, Promise<void>>();
  readonly pendingQueue = new Set<string>();
  readonly #recovery?: string;
  #restoring?: Promise<void>;
  constructor(home?: string) {
    if (home)
      this.#recovery = join(home, "app-server-daemon", "loaded-threads.json");
  }
  restore(resume: (id: string) => Promise<void>) {
    if (!this.#recovery) return;
    return (this.#restoring ??= this.#recover(this.#recovery, resume));
  }
  async #recover(path: string, resume: (id: string) => Promise<void>) {
    const saved = await readState(path).catch(() => null);
    await rm(path, { force: true }).catch(() => {});
    if (!Array.isArray(saved)) return;
    for (const id of new Set(saved)) {
      if (typeof id === "string" && /^[a-f0-9-]{36}$/.test(id))
        await resume(id).catch(() => {});
    }
  }
  broadcast(method: string, p: unknown) {
    for (const rpc of this.clients) rpc.notify(method, p);
  }
  // Serialize a thread's short state transitions across connections. Model
  // streaming and server-to-client requests continue outside this section.
  async enter<T>(method: string, p: Dict, call: () => Promise<T>): Promise<T> {
    if (
      typeof p.threadId !== "string" ||
      !/^(?:thread|turn|review)\//.test(method)
    )
      return call();
    const id = p.threadId;
    const before = this.#tails.get(id);
    const release = Promise.withResolvers<void>();
    this.#tails.set(id, release.promise);
    try {
      await before;
      return await call();
    } finally {
      release.resolve();
      if (this.#tails.get(id) === release.promise) this.#tails.delete(id);
    }
  }
  async detach(rpc: Connection) {
    this.clients.delete(rpc);
    for (const [id, s] of this.sessions) {
      const channel = s.ui.rpc;
      if (!(channel as { multiplexed?: boolean }).multiplexed) continue;
      (
        channel as typeof channel & {
          detach(rpc: Connection): boolean;
        }
      ).detach(rpc);
      // A private dynamic-tool session cannot be resumed on another transport.
      if (
        (channel as typeof channel & { empty: boolean }).empty &&
        s.ephemeral &&
        s.agent.state.options.isolated
      ) {
        this.sessions.delete(id);
        await s.close().catch(() => {});
      }
    }
  }
  async close() {
    if (this.#recovery && this.#restoring) {
      await this.#restoring;
      const ids = [...this.sessions.values()]
        .filter((s) => !s.ephemeral && s.agent.state.history.persisted)
        .map((s) => s.id)
        .sort();
      await writeAtomic(this.#recovery, ids).catch(() => {});
    }
    await Promise.allSettled([...this.sessions.values()].map((s) => s.close()));
    this.sessions.clear();
    this.clients.clear();
  }
}
