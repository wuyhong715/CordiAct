import { spawn, type ChildProcessWithoutNullStreams } from "node:child_process";
import { once } from "node:events";
import { mkdirSync, realpathSync } from "node:fs";
import { homedir } from "node:os";
import { join, resolve } from "node:path";
import { createInterface } from "node:readline";
import { aborted, errorText, type Settings } from "./types.ts";
import { activate } from "./market/activation.ts";

export interface Requests {
  call<T, E = never>(
    method: string,
    params?: unknown,
    signal?: AbortSignal,
    onEvent?: (event: E) => void,
  ): Promise<T>;
}
interface Pending {
  handle(frame: { result?: unknown; event?: unknown; error?: string }): void;
  reject(error: Error): void;
}

export function appHome(): string {
  const dir =
    process.env.CORDIACT_HOME || join(homedir(), ".cordiact", "codex");
  mkdirSync(resolve(dir), { recursive: true, mode: 0o700 });
  return realpathSync(dir);
}

// A single stdio transport per client. No listening socket or working-directory
// resolution of executables. Cancellation is acknowledged by dropping the Rust task.
export class System implements Requests {
  #child: ChildProcessWithoutNullStreams;
  #seq = 0;
  #pending = new Map<number, Pending>();
  #closed = false;
  #exit: Promise<void>;
  constructor(binary: string, root: string, home: string) {
    const child = (this.#child = spawn(binary, [], {
      cwd: root,
      stdio: "pipe",
      env: { ...process.env, CODEX_HOME: home, CORDIACT_HOME: home },
    }));
    const reader = createInterface({
      input: child.stdout,
      crlfDelay: Infinity,
    });
    reader.on("line", (line) => {
      try {
        const frame = JSON.parse(line);
        const pending = this.#pending.get(frame.id);
        if (!pending) throw Error("unknown reply id");
        pending.handle(frame);
      } catch (err) {
        this.#fail(Error(`invalid system response (${errorText(err)})`));
        child.kill();
      }
    });
    let stderr = "";
    child.stderr.setEncoding("utf8").on("data", (value) => {
      stderr = (stderr + value).slice(-2000);
    });
    this.#exit = once(child, "close")
      .then(([code]) => {
        this.#fail(Error(`cordiactd exited (${code}) ${stderr.trim()}`));
      })
      .catch((e) => this.#fail(e));
    child.stdin.on("error", (e) => this.#fail(e));
  }
  #fail(err: Error) {
    this.#closed = true;
    for (const pending of this.#pending.values()) pending.reject(err);
    this.#pending.clear();
  }
  #send(id: number, method: string, params?: unknown) {
    this.#child.stdin.write(JSON.stringify({ id, method, params }) + "\n");
  }
  async call<T, E = never>(
    method: string,
    params?: unknown,
    signal?: AbortSignal,
    onEvent?: (event: E) => void,
  ): Promise<T> {
    signal?.throwIfAborted();
    if (this.#closed) throw Error("system connection closed");
    const id = ++this.#seq;
    const cancel = () => {
      if (!this.#closed) this.#send(id, "cancel");
    };
    try {
      const data = await new Promise<T>((resolve, reject) => {
        this.#pending.set(id, {
          reject,
          handle: (frame) => {
            if ("event" in frame) {
              if (!signal?.aborted) onEvent?.(frame.event as E);
            } else if (signal?.aborted) reject(aborted());
            else if (frame.error) reject(Error(frame.error));
            else resolve(frame.result as T);
          },
        });
        this.#send(id, method, params);
        signal?.addEventListener("abort", cancel, { once: true });
      });
      if (method === "initialize") {
        const settings = data as Settings;
        if (settings.modelCatalog && settings.provider === "openai") {
          const auth = await this.call<{ mode: string | null }>(
            "auth/status",
            {},
            signal,
          );
          settings.chatgptCatalog = auth.mode === "chatgpt";
        }
        await activate(this, settings, signal);
      }
      return data;
    } finally {
      this.#pending.delete(id);
      signal?.removeEventListener("abort", cancel);
    }
  }
  async close() {
    if (!this.#closed) {
      this.#closed = true;
      this.#child.stdin.end();
    }
    const timer = setTimeout(() => this.#child.kill("SIGKILL"), 2200);
    try {
      await this.#exit;
    } finally {
      clearTimeout(timer);
    }
  }
}
