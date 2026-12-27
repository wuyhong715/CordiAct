// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/code-mode-runtime/src/
// cell_actor and session_runtime (Apache-2.0).
import { Worker } from "node:worker_threads";
import { setTimeout as delay } from "node:timers/promises";
import { assets } from "../assets.ts";
import type { Turn } from "../turn.ts";
import {
  errorText,
  integer,
  object,
  string,
  type Content,
  type Dict,
  type ToolSpec,
} from "../types.ts";
import { text } from "../loop/context.ts";
import { truncate } from "./shell.ts";
import { type Definition, type Outcome, functionSpec } from "./router.ts";

interface CellEvent {
  method: string;
  id: number;
  name: string;
  input: unknown;
  text: string;
  url: string;
  detail: string;
  key: string;
  json: string;
  delay: number;
  error: string;
}
// utils/audio/src/wav.rs measures complete frames in the bytes available,
// even when a streaming WAV overstates its data chunk size.
function shortWav(bytes: Buffer) {
  if (
    bytes.toString("ascii", 0, 4) !== "RIFF" ||
    bytes.toString("ascii", 8, 12) !== "WAVE"
  )
    return false;
  let rate = 0,
    align = 0;
  for (let i = 12; i + 8 <= bytes.length;) {
    const tag = bytes.toString("ascii", i, i + 4);
    const size = bytes.readUInt32LE(i + 4);
    const chunk = bytes.subarray(i + 8, i + 8 + size);
    if (tag === "fmt ") {
      if (chunk.length < 14) return false;
      let encoding = chunk.readUInt16LE(0);
      if (encoding === 0xfffe) {
        if (
          chunk.subarray(26, 40).toString("hex") !==
          "000000001000800000aa00389b71"
        )
          return false;
        encoding = chunk.readUInt16LE(24);
      }
      if (encoding !== 1 && encoding !== 3) return false;
      rate = chunk.readUInt32LE(4);
      align = chunk.readUInt16LE(12);
      if (!rate || !align) return false;
    } else if (tag === "data") {
      return rate > 0 && Math.floor(chunk.length / align) / rate < 0.025;
    }
    i += 8 + size + (size % 2);
  }
  return false;
}
function mediaOutput({ method, url, detail }: CellEvent): Content {
  // Validate the message at the host boundary too. A cell can replace its
  // intrinsics and bypass validation performed by JS inside the guest.
  const image = method === "image";
  const match = image
    ? /^data:(?:image\/(?:jpe?g|png|webp|gif)|application\/octet-stream);base64,([\da-z+/]+={0,2})$/i
    : /^data:(?:audio\/[\w.+-]+|application\/octet-stream);base64,([\da-z+/]+={0,2})$/i;
  const payload =
    typeof url === "string" &&
    url.length <= 24 * 1024 * 1024 &&
    match.exec(url)?.[1];
  if (!payload || payload.replace(/=+$/, "").length % 4 === 1)
    throw Error("invalid inline media");
  if (image) {
    if (!["auto", "low", "high", "original"].includes(detail))
      throw Error("invalid image detail");
    return { type: "input_image", image_url: url, detail };
  }
  if (shortWav(Buffer.from(payload, "base64")))
    return text(
      "Audio output omitted because the clip is shorter than 25 ms; use a longer clip.",
    );
  return { type: "input_audio", audio_url: url };
}
const workerUrl = new URL(
  import.meta.url.endsWith("code.ts")
    ? "../../../../dist/cell.mjs"
    : "./cell.mjs",
  import.meta.url,
);

class Cell {
  readonly turn: Turn;
  readonly id: string;
  readonly #worker: Worker;
  readonly #cancel = new AbortController();
  readonly #timers = new Map<number, NodeJS.Timeout>();
  readonly #parentAbort: () => void;
  readonly #output: Content[] = [];
  #waker?: () => void;
  #yielded = false;
  #finished = false;
  #error?: string;
  #termination?: Promise<number>;
  constructor(turn: Turn, id: string, code: string, signal: AbortSignal) {
    this.id = id;
    this.turn = turn;
    const catalog = turn.router
      .nestedSpecs(true)
      .map(({ name, description }) => ({ name, description }));
    this.#worker = new Worker(workerUrl, {
      env: {},
      argv: [],
      execArgv: [],
      workerData: { code, catalog, store: [...turn.state.storage] },
      resourceLimits: {
        maxOldGenerationSizeMb: 96,
        maxYoungGenerationSizeMb: 16,
        stackSizeMb: 4,
      },
    });
    this.#parentAbort = () => this.stop("interrupted");
    signal.addEventListener("abort", this.#parentAbort, { once: true });
    this.#worker.on("message", (event: CellEvent) => {
      void this.#receive(event).catch((e) => this.stop(errorText(e)));
    });
    this.#worker.once("error", (e) => this.stop(errorText(e)));
    this.#worker.once("exit", (code) => {
      signal.removeEventListener("abort", this.#parentAbort);
      if (!this.#finished) this.stop("unexpected worker exit " + code);
    });
  }
  get finished() {
    return this.#finished;
  }
  async #receive(e: CellEvent) {
    if (this.#finished) return;
    const reply = (result?: unknown, error?: string) => {
      if (!this.#finished)
        this.#worker.postMessage({ id: e.id, result, error });
    };
    switch (e.method) {
      case "text":
        this.#output.push(text(e.text));
        break;
      case "image":
      case "audio":
        this.#output.push(mediaOutput(e));
        break;
      case "notify":
        this.#output.push(text(e.text));
        this.#yielded = true;
        this.#waker?.();
        break;
      case "yield":
        this.#yielded = true;
        this.#waker?.();
        reply();
        break;
      case "store": {
        const map = this.turn.state.storage;
        const size = [...map.values()].reduce((size, v) => size + v.length, 0);
        if (
          e.key.length > 512 ||
          size - (map.get(e.key)?.length ?? 0) + e.json.length >
            4 * 1024 * 1024 ||
          map.size > 1024
        )
          throw Error("session cell storage limit");
        map.set(e.key, e.json);
        break;
      }
      case "timer": {
        const timer = setTimeout(
          () => {
            this.#timers.delete(e.id);
            reply();
          },
          Math.min(43_200_000, Math.max(0, e.delay)),
        );
        this.#timers.set(e.id, timer);
        break;
      }
      case "clear":
        clearTimeout(this.#timers.get(e.id));
        this.#timers.delete(e.id);
        break;
      case "invoke":
        try {
          reply(
            await this.turn.router.nested(
              e.name,
              e.input,
              this.id + "_" + e.id,
              this.#cancel.signal,
            ),
          );
        } catch (err) {
          reply(undefined, errorText(err));
        }
        break;
      case "complete":
      case "exit":
        this.stop();
        break;
      case "failed":
        this.stop(e.error);
        break;
      default:
        this.stop("unknown cell message");
    }
  }
  stop(error?: string) {
    if (this.#finished) return;
    this.#error = error;
    this.#finished = true;
    this.#cancel.abort();
    for (const timer of this.#timers.values()) clearTimeout(timer);
    this.#timers.clear();
    this.#waker?.();
    this.#termination = this.#worker.terminate();
  }
  async close() {
    this.stop();
    await this.#termination;
  }
  async collect(ms: number, limit: number): Promise<Outcome> {
    const start = performance.now();
    if (!this.#finished && !this.#yielded) {
      await new Promise<void>((resolve) => {
        const timer = setTimeout(resolve, ms);
        this.#waker = () => {
          clearTimeout(timer);
          resolve();
        };
      });
      this.#waker = undefined;
    }
    this.#yielded = false;
    const status = this.#error
      ? "Script failed"
      : this.#finished
        ? "Script completed"
        : "Script running with cell ID " + this.id;
    const elapsed = ((performance.now() - start) / 1000).toFixed(1);
    const blocks: Content[] = [
      text(`${status}\nWall time ${elapsed} seconds\nOutput:\n`),
    ];
    let left = limit;
    for (const item of this.#output.splice(0)) {
      if (item.type === "input_text") {
        if (left <= 0) continue;
        blocks.push(text(truncate(item.text, left)));
        left -= Math.ceil(Buffer.byteLength(item.text) / 4);
      } else blocks.push(item);
    }
    if (this.#error) blocks.push(text(this.#error));
    return { output: blocks, failed: !!this.#error };
  }
}
function spec(namespace: string, name: string): ToolSpec {
  const spec = assets.tools.code
    .find((t) => t.name === namespace)
    ?.tools?.find((t) => t.name === name);
  if (!spec) throw Error("missing official code tool " + name);
  return spec;
}
const pragma = (code: string): Dict => {
  const match = code.match(/^[ \t]*\/\/ @exec:[ \t]*(\{[^\r\n]*\})/);
  return match ? object(JSON.parse(match[1]!)) : {};
};
export function codeTools(turn: Turn): Definition[] {
  if (!turn.code) return [];
  const cells = new Map<string, Cell>();
  let seq = 0;
  const definition = (
    name: string,
    run: Definition["run"],
    namespace = "functions",
  ): Definition => ({
    code: true,
    namespace,
    spec: spec(namespace, name),
    run: async (input, inv) => {
      const item = { id: turn.next(), type: "tool_call", tool: name };
      turn.item("item.started", item);
      try {
        return await run(input, inv);
      } finally {
        turn.item("item.completed", item);
      }
    },
  });
  async function collect(cell: Cell, ms: number, limit: number) {
    try {
      return await cell.collect(ms, limit);
    } finally {
      if (cell.finished) {
        cells.delete(cell.id);
        await cell.close();
      }
    }
  }
  const definitions: Definition[] = [
    {
      ...definition("exec", async (input, inv) => {
        if (cells.size >= 8) throw Error("too many active code cells");
        const code = string(input);
        const opts = pragma(code);
        const ms = integer(opts.yield_time_ms, 30000, 0, 3_600_000);
        const limit = integer(opts.max_output_tokens, 10000, 1, 1_000_000);
        const cell = new Cell(turn, String(++seq), code, inv.signal);
        cells.set(cell.id, cell);
        return collect(cell, ms, limit);
      }),
      dispose: async () => {
        await Promise.all([...cells.values()].map((cell) => cell.close()));
        cells.clear();
      },
    },
    definition("wait", async (raw) => {
      const input = object(raw);
      const cell = cells.get(string(input.cell_id));
      if (!cell) throw Error("unknown cell id");
      if (input.terminate === true) cell.stop("cell terminated");
      return collect(
        cell,
        integer(input.yield_time_ms, 10000, 0, 3600000),
        integer(input.max_tokens, 10000, 1, 1_000_000),
      );
    }),
    definition("request_user_input_async", async (raw, inv) => {
      const requests = object(raw).questions;
      if (!turn.options.interactive || !Array.isArray(requests))
        return { output: "User input unavailable in this session" };
      const answers = [];
      for (const entry of requests.slice(0, 8)) {
        const question = object(entry);
        const options = Array.isArray(question.options)
          ? question.options.map((v) => string(v))
          : [];
        answers.push(
          await turn.ui.ask(string(question.title), options, inv.signal),
        );
      }
      return { output: JSON.stringify(answers) };
    }),
    definition("send_message_to_user_async", async (raw) => {
      turn.ui.notice(string(object(raw).message));
      return { output: "Message delivered" };
    }),
    definition(
      "sleep",
      async (raw, inv) => {
        const ms = integer(object(raw).duration_ms, -1, 1, 43200000);
        const start = performance.now();
        await delay(ms, undefined, { signal: inv.signal });
        return {
          output: JSON.stringify({
            elapsed_ms: Math.floor(performance.now() - start),
          }),
        };
      },
      "clock",
    ),
    {
      spec: functionSpec(
        "clock__curr_time",
        "Return the current time in UTC.",
        {},
        [],
      ),
      parallel: true,
      run: async () => {
        const value = {
          current_time:
            new Date().toISOString().slice(0, 19).replace("T", " ") + " UTC",
        };
        return { value, output: JSON.stringify(value) };
      },
    },
  ];
  if (turn.options.isolated) return definitions.slice(0, 2);
  const optional = new Set(turn.model.experimental_supported_tools);
  return definitions.filter(({ spec }) => {
    if (spec.name === "sleep" || spec.name === "clock__curr_time")
      return optional.has("clock");
    if (spec.name === "request_user_input_async")
      return (
        turn.state.path === "/root" &&
        (optional.has("request_user_input_async") ||
          optional.has("send_user_message_async"))
      );
    if (spec.name === "send_message_to_user_async")
      return (
        turn.state.path === "/root" &&
        optional.has("send_message_to_user_async")
      );
    return true;
  });
}
