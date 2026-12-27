// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/context_manager/
// history.rs and normalize.rs, and codex-rs/rollout/src/recorder.rs (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { constants } from "node:fs";
import {
  mkdir,
  open,
  readdir,
  unlink,
  type FileHandle,
} from "node:fs/promises";
import { dirname, join } from "node:path";
import {
  isCall,
  record,
  type Dict,
  type InputItem,
  type Settings,
  type Usage,
} from "../types.ts";
import { message, text } from "./context.ts";

interface Meta {
  id: string;
  cwd: string;
  timestamp: string;
  model: string;
  forked_from_id?: string;
  title?: string;
}
export interface Summary extends Meta {
  path: string;
}
const fileName = /^rollout-[\dT-]+-([0-9a-f-]{36})\.jsonl$/;
const row = (type: string, payload: unknown) =>
  JSON.stringify({ timestamp: new Date().toISOString(), type, payload }) + "\n";
const results = new Set(["function_call_output", "custom_tool_call_output"]);
export const interrupted =
  "Tool execution interrupted before completion. Check current state before retrying.";

// Keep one output per tool call. Never replay a pending operation during resume.
// Responses rejects orphaned receipts and missing pairs, even on interrupted turns.
export function normalize(items: readonly InputItem[]): InputItem[] {
  const seen = new Set<string>();
  const pending = new Map<string, string>();
  const output: InputItem[] = [];
  function close() {
    for (const [call_id, type] of pending)
      output.push(receipt(type, call_id, interrupted));
    pending.clear();
  }
  for (const item of items) {
    if (isCall(item)) {
      if (!item.call_id || seen.has(item.call_id)) continue;
      seen.add(item.call_id);
      pending.set(item.call_id, item.type);
    } else if (results.has(item.type)) {
      if (!item.call_id || item.type !== pending.get(item.call_id) + "_output")
        continue;
      pending.delete(item.call_id);
    } else if (item.type === "message" && item.role === "user") close();
    output.push(item);
  }
  close();
  return output;
}

export function receipt(
  type: string,
  call_id: string,
  output: unknown,
): InputItem {
  return {
    type: type + "_output",
    id: (type === "custom_tool_call" ? "ctco_" : "fco_") + randomUUIDv7(),
    call_id,
    output,
  };
}

async function* files(dir: string, depth = 0): AsyncGenerator<string> {
  const entries = await readdir(dir, { withFileTypes: true }).catch(() => []);
  for (const entry of entries.sort((a, b) => b.name.localeCompare(a.name))) {
    if (depth < 3 && entry.isDirectory() && /^\d{2,4}$/.test(entry.name))
      yield* files(join(dir, entry.name), depth + 1);
    else if (entry.isFile() && fileName.test(entry.name))
      yield join(dir, entry.name);
  }
}
async function readRows(path: string, firstOnly = false): Promise<Dict[]> {
  const file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW);
  const rows: Dict[] = [];
  try {
    if (!(await file.stat()).isFile()) throw Error("not a session file");
    const lines = file.readLines({ autoClose: false });
    let corrupt = false;
    for await (const line of lines) {
      if (corrupt) throw Error("damaged session log");
      if (!line.trim()) continue;
      try {
        const parsed = JSON.parse(line);
        if (!record(parsed) || !record(parsed.payload)) throw Error();
        rows.push(parsed);
      } catch {
        corrupt = true;
      }
      if (firstOnly) break;
    }
  } finally {
    await file.close();
  }
  return rows;
}
export async function listSessions(
  settings: Settings,
  limit = 20,
  match = "",
): Promise<Summary[]> {
  const found: Summary[] = [];
  for await (const path of files(join(settings.home, "sessions"))) {
    if (match && !path.endsWith("-" + match + ".jsonl")) continue;
    const meta = (await readRows(path, true).catch(() => []))[0];
    if (meta?.type !== "session_meta" || !record(meta.payload)) continue;
    const data = meta.payload;
    if (
      data.originator !== "cordiact" ||
      data.cwd !== settings.root ||
      typeof data.id !== "string" ||
      !path.endsWith("-" + data.id + ".jsonl")
    )
      continue;
    found.push({ ...(data as unknown as Meta), path });
    if (found.length >= limit) break;
  }
  return found;
}
export interface Resume {
  id: string;
  fork: boolean;
}
export class History {
  readonly id: string;
  readonly meta: Meta;
  items: InputItem[] = [];
  #file?: FileHandle;
  #lock?: string;
  #path?: string;
  #saved = 0;
  #new = true;
  private constructor(meta: Meta, path?: string) {
    this.meta = meta;
    this.id = meta.id;
    this.#path = path;
  }
  static async create(
    c: Settings,
    model: string,
    ephemeral: boolean,
    resume?: Resume,
  ): Promise<History> {
    const now = new Date().toISOString();
    const id = randomUUIDv7();
    const save = !ephemeral && c.history !== "none";
    const dir = join(c.home, "sessions", ...now.slice(0, 10).split("-"));
    const path = join(
      dir,
      `rollout-${now.slice(0, 19).replaceAll(":", "-")}-${id}.jsonl`,
    );
    const meta: Meta = { id, timestamp: now, cwd: c.root, model };
    if (!resume) return new History(meta, save ? path : undefined);
    if (resume.id !== "last" && !/^[0-9a-f-]{36}$/.test(resume.id))
      throw Error("invalid session id");
    const previous = (
      await listSessions(c, 1, resume.id === "last" ? "" : resume.id)
    )[0];
    if (!previous) throw Error("no saved session in this directory");
    const { path: oldPath, ...oldMeta } = previous;
    const history = resume.fork
      ? new History(
          { ...meta, forked_from_id: previous.id },
          save ? path : undefined,
        )
      : new History(oldMeta, save ? oldPath : undefined);
    try {
      if (!resume.fork && save) await history.#open(false);
      const rows = await readRows(oldPath);
      const items: InputItem[] = [];
      for (const r of rows) {
        const p = r.payload;
        if (!record(p)) continue;
        if (r.type === "response_item" && typeof p.type === "string")
          items.push(p as InputItem);
        if (r.type === "compacted" && Array.isArray(p.replacement_history)) {
          items.length = 0;
          items.push(...(p.replacement_history as InputItem[]));
        }
      }
      history.items = normalize(items);
      history.#saved = resume.fork ? 0 : items.length;
      return history;
    } catch (e) {
      await history.close();
      throw e;
    }
  }

  async #open(fresh: boolean) {
    if (!this.#path || this.#file) return;
    await mkdir(dirname(this.#path), { recursive: true, mode: 0o700 });
    const lock = this.#path + ".lock";
    try {
      const h = await open(lock, "wx", 0o600);
      this.#lock = lock;
      try {
        await h.writeFile(String(process.pid));
      } finally {
        await h.close();
      }
    } catch (e) {
      if ((e as NodeJS.ErrnoException).code === "EEXIST")
        throw Error("session already in use, fork it to continue separately");
      throw e;
    }
    this.#file = await open(
      this.#path,
      constants.O_WRONLY |
        constants.O_APPEND |
        constants.O_NOFOLLOW |
        (fresh ? constants.O_CREAT | constants.O_EXCL : 0),
      0o600,
    );
    this.#new = fresh;
  }

  async flush(event?: Dict) {
    if (!this.#path) return;
    await this.#open(true);
    const pending = this.items.slice(this.#saved);
    let data = this.#new
      ? row("session_meta", {
          ...this.meta,
          session_id: this.id,
          originator: "cordiact",
          source: "cli",
        })
      : "";
    data += pending.map((i) => row("response_item", i)).join("");
    if (event) data += row("event_msg", event);
    if (data) await this.#file!.appendFile(data);
    this.#new = false;
    this.#saved = this.items.length;
  }
  async start(input: InputItem, turn: string) {
    if (!this.meta.title)
      this.meta.title = input.content
        ?.flatMap((v) => (v.type === "input_text" ? [v.text] : []))
        .join(" ")
        .replace(/\s+/g, " ")
        .slice(0, 100);
    this.items.push(input);
    await this.flush({ type: "task_started", turn_id: turn });
  }
  async complete(turn: string, last: string, usage: Usage) {
    await this.flush({
      type: "task_complete",
      turn_id: turn,
      last_agent_message: last,
      usage,
    });
    await this.#file?.sync();
  }
  async compact(
    summary: string,
    prefix: string,
    tail: InputItem[] = [],
    keep: InputItem[] = [],
  ) {
    const replacement = [
      ...keep,
      message("user", text(prefix + "\n" + summary)),
      ...tail,
    ];
    await this.flush();
    if (this.#file)
      await this.#file.appendFile(
        row("compacted", {
          message: summary,
          replacement_history: replacement,
        }),
      );
    this.items = replacement;
    this.#saved = replacement.length;
  }
  async close() {
    try {
      await this.#file?.close();
    } finally {
      if (this.#lock) await unlink(this.#lock).catch(() => {});
      this.#lock = undefined;
      this.#file = undefined;
    }
  }
}
