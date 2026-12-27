// Adapted from OpenAI Codex rust-v0.180.0 app-server/src/{transport,
// message_processor}.rs and app-server-protocol (Apache-2.0).
import { aborted, errorText, object, record, type Dict } from "@cordiact/agent";
type Id = number | string;
export const MAX_FRAME = 64 * 1024 * 1024;

// JSONL over a pipe can fragment a Unicode scalar across reads. Bound the
// partial frame before decoding it and recover at the next newline.
export async function* frames(input: AsyncIterable<Buffer>) {
  let parts: Buffer[] = [];
  let size = 0;
  for await (const chunk of input) {
    let start = 0;
    while (start < chunk.length) {
      const end = chunk.indexOf(10, start);
      const part = chunk.subarray(start, end === -1 ? chunk.length : end);
      size += part.length;
      if (size <= MAX_FRAME) parts.push(part);
      if (end === -1) break;
      yield size > MAX_FRAME
        ? null
        : Buffer.concat(parts, size).toString("utf8");
      parts = [];
      size = 0;
      start = end + 1;
    }
  }
  if (size)
    yield size > MAX_FRAME ? null : Buffer.concat(parts, size).toString("utf8");
}
export class RpcError extends Error {
  readonly code: number;
  readonly data?: Dict;
  constructor(code: number, message: string, data?: Dict) {
    super(message);
    this.code = code;
    this.data = data;
  }
}
// protocol/src/user_input.rs and turn_processor.rs count Unicode scalars
// across text parts. Avoid materializing an array of scalars for large frames.
export function validateInputText(parts: string[]) {
  const max = 1 << 20;
  let count = 0;
  for (const part of parts) {
    if (!part.isWellFormed())
      throw new RpcError(-32602, "invalid Unicode input");
    for (const _ of part) count++;
  }
  if (count > max)
    throw new RpcError(
      -32602,
      `Input exceeds the maximum length of ${max} characters.`,
      {
        input_error_code: "input_too_large",
        max_chars: max,
        actual_chars: count,
      },
    );
}
export interface Response {
  result: unknown;
  after?: () => void;
}
export const answer = (result: unknown, after?: () => void): Response => ({
  result,
  after,
});
type Receiver = (
  method: string,
  params: Dict,
  notification: boolean,
) => Promise<Response>;
type Reply = { resolve: (result: Dict) => void; reject: (e: Error) => void };
export interface Wire {
  messages: AsyncIterable<string | null>;
  send: (data: string) => void;
  close: () => void;
}
export type Endpoint = Pick<Connection, "request" | "notify" | "experimental">;
export class Connection {
  readonly #wire?: Wire;
  constructor(wire?: Wire) {
    this.#wire = wire;
  }
  experimental = false;
  #outstanding = new Map<Id, Reply>();
  #next = 0;
  #closed = false;
  get closed() {
    return this.#closed;
  }
  readonly blockedNotifications = new Set<string>();
  #write(value: unknown) {
    if (this.#closed) return;
    const body = JSON.stringify(value);
    if (this.#wire) this.#wire.send(body);
    else process.stdout.write(body + "\n");
  }
  notify(method: string, params: unknown) {
    if (method === "thread/readState/changed" && !this.experimental) return;
    if (!this.blockedNotifications.has(method))
      this.#write({ method, params, emittedAtMs: Date.now() });
  }
  async request(method: string, params: Dict, signal: AbortSignal) {
    if (this.#closed) throw aborted();
    signal.throwIfAborted();
    const id = "server-" + ++this.#next;
    const pending = Promise.withResolvers<Dict>();
    this.#outstanding.set(id, pending);
    const cancel = () => pending.reject(aborted());
    signal.addEventListener("abort", cancel, { once: true });
    try {
      this.#write({ method, params, id });
      return await pending.promise;
    } finally {
      this.#outstanding.delete(id);
      this.notify("serverRequest/resolved", {
        threadId: params.threadId,
        requestId: id,
      });
      signal.removeEventListener("abort", cancel);
    }
  }
  async #line(line: string, receive: Receiver) {
    let id: Id | undefined;
    let notification = false;
    try {
      let value;
      try {
        value = JSON.parse(line);
      } catch {
        throw new RpcError(-32700, "Parse error");
      }
      if (
        !record(value) ||
        ("id" in value &&
          typeof value.id !== "string" &&
          !Number.isSafeInteger(value.id))
      )
        throw new RpcError(-32600, "Invalid request");
      id = value.id as Id | undefined;
      if (
        id !== undefined &&
        !value.method &&
        ("result" in value || "error" in value)
      ) {
        const pending = this.#outstanding.get(id);
        if (pending) {
          if (value.error || !record(value.result))
            pending.reject(Error("client declined the request"));
          else pending.resolve(value.result);
        }
        return;
      }
      if (typeof value.method !== "string")
        throw new RpcError(-32600, "Invalid method");
      notification = id === undefined;
      const response = await receive(
        value.method,
        object(value.params ?? {}),
        notification,
      );
      if (!notification) {
        if (response.result instanceof Promise) {
          void response.result.then(
            (result) => this.#write({ id, result }),
            (error) =>
              this.#write({
                id,
                error: {
                  code: error instanceof RpcError ? error.code : -32603,
                  data: error instanceof RpcError ? error.data : undefined,
                  message: errorText(error),
                },
              }),
          );
        } else this.#write({ id, result: response.result });
      }
      response.after?.();
    } catch (e) {
      if (!notification)
        this.#write({
          id: id ?? null,
          error: {
            code: e instanceof RpcError ? e.code : -32602,
            data: e instanceof RpcError ? e.data : undefined,
            message: errorText(e),
          },
        });
    }
  }
  async listen(receive: Receiver, signal: AbortSignal) {
    // Mutations run in order. The sampling loop runs separately so interrupts,
    // steering and approval responses never wait behind a model request.
    const close = () => {
      if (this.#wire) this.#wire.close();
      else process.stdin.destroy();
    };
    const failed = () => {
      this.#closed = true;
      close();
    };
    if (!this.#wire) process.stdout.on("error", failed);
    signal.addEventListener("abort", close, { once: true });
    try {
      if (signal.aborted) return;
      for await (const line of this.#wire?.messages ?? frames(process.stdin)) {
        if (signal.aborted || this.#closed) break;
        if (line === null)
          this.#write({
            id: null,
            error: { code: -32600, message: "frame exceeds 64 MiB" },
          });
        else if (line.trim()) await this.#line(line, receive);
      }
    } catch (e) {
      if (!signal.aborted && !this.#closed) throw e;
    } finally {
      this.#closed = true;
      signal.removeEventListener("abort", close);
      if (!this.#wire) process.stdout.off("error", failed);
      for (const request of this.#outstanding.values())
        request.reject(aborted());
      this.#outstanding.clear();
    }
  }
}
