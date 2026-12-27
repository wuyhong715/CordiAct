// Adapted from OpenAI Codex rust-v0.180.0 app-server-client and
// exec/src/lib.rs::handle_server_request (Apache-2.0).
import { randomUUID } from "node:crypto";
import {
  assets,
  aborted,
  object,
  record,
  string,
  type Dict,
} from "@cordiact/agent";
import { RpcError, type Wire } from "./connection.ts";
import { connect } from "./wire.ts";

type Pending = ReturnType<typeof Promise.withResolvers<Dict>>;
export type Notification = (method: string, params: Dict) => void;
type Handler = (
  method: string,
  params: Dict,
  signal: AbortSignal,
) => Promise<Dict>;

export class Client {
  #next = 0;
  #closed?: Error;
  #cancellation = new AbortController();
  readonly closed = this.#cancellation.signal;
  #pending = new Map<number | string, Pending>();
  #wire: Wire;
  #inbound = new Map<unknown, AbortController>();
  #disconnected = Promise.withResolvers<Error>();
  readonly disconnected = this.#disconnected.promise;
  onMessage: Notification = () => {};
  info: Dict = {};
  onRequest?: Handler;
  constructor(
    wire: Wire,
    private readonly useUuid = false,
  ) {
    this.#wire = wire;
    void this.#receive();
  }

  static async open(
    endpoint: string,
    signal: AbortSignal,
    tokenEnv?: string,
    name = "cordiact_exec",
    timeout = 10_000,
  ) {
    const client = new Client(
      await connect(endpoint, signal, tokenEnv, timeout),
    );
    return client.initialize(name, timeout);
  }
  async initialize(name: string, timeout = 10_000) {
    try {
      this.info = await this.call(
        "initialize",
        {
          clientInfo: { name, version: assets.version },
          capabilities: {
            experimentalApi: true,
            optOutNotificationMethods: [],
          },
        },
        timeout,
      );
      this.send({ method: "initialized" });
      return this;
    } catch (e) {
      this.close();
      throw e;
    }
  }
  send(message: Dict) {
    if (this.#closed) throw this.#closed;
    this.#wire.send(JSON.stringify(message));
  }
  async call<T = Dict>(
    method: string,
    params: Dict = {},
    timeout = 60_000,
  ): Promise<T> {
    const id = this.useUuid ? randomUUID() : ++this.#next;
    const pending = Promise.withResolvers<Dict>();
    const timer = setTimeout(
      () => pending.reject(Error(method + " timed out")),
      timeout,
    );
    this.#pending.set(id, pending);
    try {
      this.send({ id, method, params });
      return (await pending.promise) as T;
    } finally {
      clearTimeout(timer);
      this.#pending.delete(id);
    }
  }
  async #request(id: unknown, method: string, params: Dict) {
    if (this.#inbound.has(id)) throw Error("duplicate server request");
    const cancel = new AbortController();
    this.#inbound.set(id, cancel);
    let reply: Dict;
    try {
      let result: Dict;
      if (this.onRequest)
        result = await this.onRequest(method, params, cancel.signal);
      else if (method === "mcpServer/elicitation/request")
        result = { action: "cancel", content: null, _meta: null };
      else
        throw Error(
          method +
            " is not supported in exec mode for thread `" +
            String(params.threadId ?? "") +
            "`",
        );
      reply = { id, result };
    } catch (e) {
      reply = {
        id,
        error: {
          code: -32603,
          message: e instanceof Error ? e.message : "request declined",
        },
      };
    }
    if (this.#inbound.get(id) === cancel) this.#inbound.delete(id);
    if (!this.#closed && !cancel.signal.aborted) this.send(reply);
  }
  async #receive() {
    try {
      for await (const line of this.#wire.messages) {
        if (line == null) throw Error("message too large");
        const m = object(JSON.parse(line));
        if (m.method != null) {
          const method = string(m.method),
            params = object(m.params ?? {});
          if (m.id == null) {
            if (method === "serverRequest/resolved") {
              this.#inbound.get(params.requestId)?.abort();
              this.#inbound.delete(params.requestId);
            }
            this.onMessage(method, params);
          } else
            void this.#request(m.id, method, params).catch((e) =>
              this.close(e),
            );
          continue;
        }
        const pending =
          typeof m.id === "number" || typeof m.id === "string"
            ? this.#pending.get(m.id)
            : undefined;
        if (!pending) continue;
        if (record(m.error)) {
          pending.reject(
            new RpcError(
              Number(m.error.code),
              string(m.error.message),
              record(m.error.data) ? m.error.data : undefined,
            ),
          );
        } else pending.resolve(object(m.result ?? {}));
      }
      this.close(Error("app-server disconnected"));
    } catch (e) {
      this.close(e instanceof Error ? e : Error("invalid app-server message"));
    }
  }
  close(reason: Error = aborted()) {
    if (this.#closed) return;
    this.#closed = reason;
    this.#cancellation.abort(reason);
    for (const pending of this.#pending.values()) pending.reject(reason);
    this.#pending.clear();
    for (const cancel of this.#inbound.values()) cancel.abort();
    this.#inbound.clear();
    this.#disconnected.resolve(reason);
    this.#wire.close();
  }
}
