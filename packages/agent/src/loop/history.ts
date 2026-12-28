// Adapted from OpenAI Codex rust-v0.181.0-alpha.32, codex-rs/core/src/context_manager/
// history.rs and normalize.rs, and codex-rs/rollout/src/recorder.rs (Apache-2.0).
import { isDeepStrictEqual } from "node:util";
import { randomUUID, randomUUIDv7 } from "node:crypto";
import { constants } from "node:fs";
import {
  link,
  lstat,
  mkdir,
  realpath,
  rename,
  unlink,
  open,
  readdir,
  stat,
  writeFile,
  type FileHandle,
} from "node:fs/promises";
import { dirname, isAbsolute, join, relative } from "node:path";
import {
  isCall,
  record,
  type Dict,
  type InputItem,
  type Settings,
  type Usage,
  type Item,
  summaryParts,
  type Goal,
} from "../types.ts";
import {
  externalHeader,
  importedActivity,
  importedItem,
  userRow,
  firstPrompt,
  Rollout,
} from "./rollout.ts";
import { Receipts } from "./receipts.ts";
import type { Injection, Retention } from "./injection.ts";
import type { TurnPreferences } from "./preferences.ts";
import type { Requests } from "../system.ts";
import { message, text } from "./context.ts";
import { forkPrefix, startOfTurn, type ForkBoundary } from "./fork.ts";
import { SessionEventLog } from "../session-events.ts";
import type { ThreadEvent } from "../types.ts";

export interface ConversationDefaults {
  effort?: string;
  summary?: string;
  tier?: string;
  subagents?: boolean;
  readMemories?: boolean;
  reviewer?: "auto_review" | "user";
}
interface Meta {
  conversation?: ConversationDefaults;
  thread_source?: string;
  no_environment?: boolean;
  dynamic_tools?: import("@codex-v2/DynamicToolSpec").DynamicToolSpec[];
  id: string;
  cwd: string;
  timestamp: string;
  model: string;
  forked_from_id?: string;
  title?: string;
  name?: string;
  model_provider?: string;
  memory_scope?: string;
  memory_mode?: "enabled" | "disabled" | "polluted";
  source?: "cli" | "exec" | "appServer";
  client?: string;
  updatedAt?: number;
}
export interface Summary extends Meta {
  path: string;
}
const fileName = /^rollout-[\dT-]+-([0-9a-f-]{36})\.jsonl$/;
const results = new Set([
  "function_call_output",
  "custom_tool_call_output",
  "tool_search_output",
]);
export const interrupted =
  "Tool execution interrupted before completion. Check current state before retrying.";
const newId = typeof randomUUIDv7 === "function" ? randomUUIDv7 : randomUUID;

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
    } else if (item.type === "function_call_output" && item.call_id == null) {
      // Named and anonymous unpaired context supplied by the host or client.
    } else if (results.has(item.type)) {
      if (!item.call_id || item.type !== outputType(pending.get(item.call_id)))
        continue;
      pending.delete(item.call_id);
    } else if (item.type === "message" && item.role === "user") close();
    output.push(item);
  }
  close();
  return output;
}

function outputType(type?: string) {
  return type === "tool_search_call" ? "tool_search_output" : type + "_output";
}
export function receipt(
  type: string,
  call_id: string,
  output: unknown,
): InputItem {
  if (type === "tool_search_call")
    return {
      type: "tool_search_output",
      id: "tso_" + randomUUIDv7(),
      call_id,
      status: "completed",
      execution: "client",
      tools: Array.isArray(output) ? output : [],
    };
  return {
    type: outputType(type),
    id: (type === "custom_tool_call" ? "ctco_" : "fco_") + newId(),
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
// Only the holder of the system's advisory writer lock may repair a torn
// final line. Preserve the incomplete bytes next to the rollout for recovery.
async function repairTail(path: string, file: FileHandle) {
  const { size } = await file.stat();
  if (!size) return;
  const chunks: Buffer[] = [];
  let end = size,
    start = 0;
  while (end > 0) {
    start = Math.max(0, end - 65536);
    const buf = Buffer.alloc(end - start);
    const { bytesRead } = await file.read(buf, 0, buf.length, start);
    if (bytesRead !== buf.length) throw Error("session changed during resume");
    const newline = buf.lastIndexOf(10);
    if (newline >= 0) {
      start += newline + 1;
      chunks.unshift(buf.subarray(newline + 1));
      break;
    }
    chunks.unshift(buf);
    end = start;
  }
  if (start === size) return;
  const tail = Buffer.concat(chunks);
  try {
    const last = JSON.parse(tail.toString("utf8"));
    if (!record(last) || !record(last.payload)) throw Error();
  } catch {
    if (!start) throw Error("damaged session header");
    await writeFile(path + ".partial-" + randomUUIDv7(), tail, {
      flag: "wx",
      mode: 0o600,
    });
    await file.truncate(start);
    return;
  }
  await file.appendFile("\n");
}
export async function readRows(
  path: string,
  limit: boolean | number = false,
  strict = false,
): Promise<Dict[]> {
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
        if (strict) throw Error("damaged session log");
        corrupt = true;
      }
      if (limit === true || (typeof limit === "number" && rows.length >= limit))
        break;
    }
  } finally {
    await file.close();
  }
  return rows;
}
function importedModel(rows: Dict[]) {
  for (let i = rows.length - 1; i >= 0; i--) {
    const row = rows[i]!;
    if (!record(row.payload)) continue;
    const p =
      row.type === "turn_context"
        ? row.payload
        : row.type === "event_msg" &&
            row.payload.type === "thread_settings_applied" &&
            record(row.payload.thread_settings)
          ? row.payload.thread_settings
          : undefined;
    if (typeof p?.model === "string" && /^[^\s\0]{1,256}$/.test(p.model))
      return p.model;
  }
}

// Keep the original rollout intact for other clients. When making a native
// fork, retain display and response history without importing capabilities.
function portable(rows: Dict[]) {
  const out: Dict[] = [];
  for (const row of rows) {
    const p = row.payload;
    if (!record(p)) continue;
    if (row.type === "response_item") {
      const payload = importedItem(row);
      if (payload) out.push({ ...row, payload });
    } else if (
      row.type === "compacted" &&
      Array.isArray(p.replacement_history)
    ) {
      const replacement = p.replacement_history.flatMap(
        (item) => importedItem({ type: "response_item", payload: item }) ?? [],
      );
      out.push({
        ...row,
        payload: { message: p.message, replacement_history: replacement },
      });
    } else if (row.type === "event_msg") {
      if (p.type === "task_started") {
        const {
          type,
          turn_id,
          started_at,
          collaboration_mode_kind,
          user_shell_command,
        } = p;
        out.push({
          ...row,
          payload: {
            type,
            turn_id,
            started_at,
            collaboration_mode_kind,
            user_shell_command,
          },
        });
      } else if (
        [
          "task_complete",
          "turn_aborted",
          "item_completed",
          "token_count",
        ].includes(String(p.type))
      )
        out.push(row);
    } else if (row.type === "token_usage_record") out.push(row);
  }
  return out;
}

export async function listSessions(
  settings: Pick<Settings, "home" | "root">,
  limit = 20,
  match = "",
  allRoots = false,
  archived = false,
): Promise<Summary[]> {
  const found: Summary[] = [];
  const base = join(settings.home, "sessions", archived ? "archived" : "");
  if ((await realpath(base).catch(() => null)) !== base) return found;
  for await (const path of files(base)) {
    if (match && !path.endsWith("-" + match + ".jsonl")) continue;
    const meta = (await readRows(path, true).catch(() => []))[0];
    if (meta?.type !== "session_meta" || !record(meta.payload)) continue;
    const data = meta.payload;
    if (
      (data.originator !== "cordiact" && !externalHeader(data)) ||
      data.creator_user_id != null ||
      data.creator_account_id != null ||
      typeof data.cwd !== "string" ||
      !isAbsolute(data.cwd) ||
      data.cwd.includes("\0") ||
      (!allRoots && data.cwd !== settings.root) ||
      typeof data.id !== "string" ||
      !/^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/.test(data.id) ||
      !path.endsWith("-" + data.id + ".jsonl")
    )
      continue;
    const info = await stat(path).catch(() => undefined);
    if (!info) continue;
    let selected = data as unknown as Meta;
    if (data.originator !== "cordiact") {
      const rows = await readRows(path, 32).catch(() => []);
      if (!rows.length) continue;
      selected = {
        id: data.id,
        cwd: data.cwd,
        timestamp: String(data.timestamp),
        source:
          data.source === "exec"
            ? "exec"
            : data.source === "cli"
              ? "cli"
              : "appServer",
        thread_source:
          typeof data.thread_source === "string" ? data.thread_source : "user",
        client: String(data.originator),
        memory_mode: "disabled",
        model_provider:
          typeof data.model_provider === "string"
            ? data.model_provider
            : undefined,
        model: importedModel(rows) ?? "",
        title: firstPrompt(rows),
        name: typeof data.name === "string" ? data.name : undefined,
      };
    }
    found.push({
      ...selected,
      path,
      updatedAt: Math.floor(info.mtimeMs / 1000),
    });
    if (found.length >= limit) break;
  }
  return found;
}
export async function findSession(
  c: Pick<Settings, "home" | "root">,
  resume: Resume,
) {
  const byId = /^[0-9a-f-]{36}$/.test(resume.id);
  return (
    await listSessions(
      c,
      byId ? 1 : 5000,
      byId ? resume.id : "",
      resume.crossRoot === true,
    )
  )
    .filter(
      (s) =>
        byId ||
        (!resume.literalName && resume.id === "last") ||
        s.name === resume.id,
    )
    .filter((s) => !resume.interactiveOnly || byId || s.source !== "exec")
    .sort(
      (a, b) =>
        b.updatedAt! - a.updatedAt! || b.timestamp.localeCompare(a.timestamp),
    )[0];
}

export async function savedSession(
  settings: Pick<Settings, "home" | "root">,
  target: string,
  archived = false,
  local = false,
) {
  const id = /^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(target)
    ? target.toLowerCase()
    : undefined;
  const entries = await listSessions(
    settings,
    id ? 1 : 10000,
    id ?? "",
    !local,
    archived,
  );
  return entries
    .filter((s) => id || (local && target === "last") || s.name === target)
    .sort(
      (a, b) =>
        b.updatedAt! - a.updatedAt! || b.timestamp.localeCompare(a.timestamp),
    )[0];
}

export async function deleteSession(
  system: Requests,
  settings: Settings,
  id: string,
) {
  if (!/^[0-9a-f-]{36}$/.test(id)) throw Error("invalid thread id");
  const entry =
    (await savedSession(settings, id)) ??
    (await savedSession(settings, id, true));
  if (!entry) throw Error("unknown thread");
  const { path } = entry;
  const before = await lstat(path, { bigint: true });
  if (
    !before.isFile() ||
    before.nlink !== 1n ||
    (await realpath(path)) !== path
  )
    throw Error("invalid session path");
  await system.call("session/acquire", { path });
  try {
    const current = await lstat(path, { bigint: true });
    if (
      current.dev !== before.dev ||
      current.ino !== before.ino ||
      current.nlink !== 1n
    )
      throw Error("session changed during delete");
    await unlink(path);
    new Receipts(settings.home).remove(id);
  } finally {
    await system.call("session/release", { path });
  }
  return entry;
}
// Archive under an unscanned sibling tree within sessions/. A hard link gives
// no-clobber semantics on the private filesystem, including concurrent moves.
export async function moveSession(
  system: Requests,
  c: Settings,
  id: string,
  archive: boolean,
) {
  if (!/^[0-9a-f-]{36}$/.test(id)) throw Error("invalid thread id");
  const entry = (await listSessions(c, 1, id, true, !archive))[0];
  if (!entry) throw Error("unknown thread");
  const normal = join(c.home, "sessions");
  const archived = join(normal, "archived");
  const target = join(
    archive ? archived : normal,
    relative(archive ? normal : archived, entry.path),
  );
  const dir = dirname(target);
  await mkdir(dir, { recursive: true, mode: 0o700 });
  if ((await realpath(dir)) !== dir) throw Error("invalid archive directory");
  const path = entry.path;
  await system.call("session/acquire", { path });
  try {
    const file = await stat(path, { bigint: true });
    if (!file.isFile() || file.nlink !== 1n)
      throw Error("invalid session path");
    await link(path, target);
    try {
      await unlink(path);
    } catch (e) {
      await unlink(target).catch(() => {});
      throw e;
    }
  } finally {
    await system.call("session/release", { path });
  }
  return { ...entry, path: target };
}

// Keep a UI-independent transcript of prior turns. Compaction affects the
// model context, never the user's ability to inspect previous messages.
export interface SavedTurn {
  planMode?: boolean;
  id: string;
  messages: InputItem[];
  activities?: { at: number; item: Item }[];
  start?: number;
  end?: number;
  error?: string;
  usage?: Partial<Usage>;
  view?: Dict;
}
function transcript(rows: Dict[]) {
  const turns = new Map<string, SavedTurn>();
  const contextual = new Set<string>();
  let current: SavedTurn | undefined;
  let input: InputItem | undefined;
  let reviewInput = false;
  for (const row of rows) {
    const p = row.payload;
    if (!record(p)) continue;
    if (
      current &&
      row.type === "token_usage_record" &&
      record(p.turn_token_usage)
    )
      current.usage = p.turn_token_usage;
    if (
      current &&
      row.type === "event_msg" &&
      p.type === "item_completed" &&
      record(p.item)
    ) {
      const item = importedActivity(p.item);
      if (item)
        (current.activities ??= []).push({ at: current.messages.length, item });
    }
    if (current && row.type === "response_item" && p.type === "reasoning") {
      const parts = summaryParts(p as InputItem);
      if (parts.length)
        (current.activities ??= []).push({
          at: current.messages.length,
          item: {
            type: "reasoning",
            id: String(
              p.id ?? current.id + "-summary-" + current.activities!.length,
            ),
            text: parts.join("\n"),
            summary: parts,
          },
        });
    }
    if (
      current &&
      row.type === "event_msg" &&
      p.type === "visible_activity" &&
      Array.isArray(p.items)
    ) {
      for (const item of p.items) {
        if (
          record(item) &&
          typeof item.type === "string" &&
          typeof item.id === "string"
        )
          (current.activities ??= []).push({
            at: current.messages.length,
            item: item as Item,
          });
      }
      continue;
    }
    if (
      row.type === "event_msg" &&
      p.type === "context_inputs" &&
      Array.isArray(p.ids)
    ) {
      for (const id of p.ids) if (typeof id === "string") contextual.add(id);
      continue;
    }
    if (row.type === "response_item" && p.type === "message") {
      if (typeof p.id === "string" && contextual.has(p.id)) continue;
      if (p.role !== "assistant" && !userRow(row)) continue;
      if (reviewInput && p.role === "user") {
        reviewInput = false;
        continue;
      }
      if (current) current.messages.push(p as InputItem);
      else if (p.role === "user") input = p as InputItem;
    }
    if (row.type !== "event_msg") continue;
    if (
      p.type === "app_turn" &&
      record(p.turn) &&
      typeof p.turn.id === "string" &&
      Array.isArray(p.turn.items)
    ) {
      const id = p.turn.id;
      const t = turns.get(id) ?? { id, messages: [] };
      turns.set(id, { ...t, view: p.turn });
      continue;
    }
    if (typeof p.turn_id !== "string") continue;
    const at =
      typeof row.timestamp === "string" ? Date.parse(row.timestamp) : undefined;
    if (p.type === "task_started") {
      if (Array.isArray(p.context_ids))
        for (const id of p.context_ids)
          if (typeof id === "string") contextual.add(id);
      if (current) {
        current.error = interrupted;
        // Recovery writes the next input directly after the interrupted turn.
        if (
          row.ordinal == null &&
          current.messages.at(-1)?.role === "user" &&
          current.messages.length > 1
        )
          input = current.messages.pop();
      }
      if (typeof p.user_shell_command === "string") input = undefined;
      reviewInput =
        typeof p.review_hint === "string" && row.ordinal != null && !input;
      if (typeof p.review_hint === "string")
        input = message("user", text("/review " + p.review_hint));
      current = {
        id: p.turn_id,
        messages: input ? [input] : [],
        start: at,
        planMode: p.plan_mode === true || p.collaboration_mode_kind === "plan",
      };
      turns.set(current.id, current);
      input = undefined;
    } else if (
      current &&
      current.id === p.turn_id &&
      (p.type === "task_complete" || p.type === "turn_aborted")
    ) {
      current.end = at;
      if (p.type === "turn_aborted")
        current.error = String(p.detail ?? p.reason ?? interrupted);
      if (record(p.usage)) current.usage = p.usage;
      current = undefined;
    }
  }
  if (current) current.error = interrupted;
  return [...turns.values()];
}
export async function readTranscript(entry: Summary) {
  const rows = await readRows(entry.path);
  return transcript(
    record(rows[0]?.payload) && externalHeader(rows[0].payload)
      ? portable(rows)
      : rows,
  );
}

export interface Resume {
  id: string;
  fork: boolean;
  boundary?: ForkBoundary;
  crossRoot?: boolean;
  interactiveOnly?: boolean;
  literalName?: boolean;
  startIfMissing?: boolean;
}
export class History {
  readonly id: string;
  readonly meta: Meta;
  preferences?: TurnPreferences;
  items: InputItem[] = [];
  goal?: Goal;
  readonly savedTurns: SavedTurn[] = [];
  /** Derived consumers can rebuild this view without changing rollout format. */
  readonly eventLog = new SessionEventLog<ThreadEvent>();
  // Ephemeral sessions keep only their visible history in memory. Never
  // carry private response payloads through compaction for presentation.
  readonly #temporary: Dict[] = [];
  readonly #activity: Item[] = [];
  readonly #hidden: string[] = [];
  markContext(items: InputItem[]) {
    for (const item of items) {
      if (item.type !== "message" || !item.id) continue;
      this.#contextIds.add(item.id);
      if (this.#path) this.#hidden.push(item.id);
    }
  }
  recordActivity(item: Item) {
    this.#activity.push(item);
  }
  recordEvent(event: ThreadEvent, timestamp = Date.now()) {
    return this.eventLog.append(event, timestamp);
  }
  #file?: FileHandle;
  #rollout: Rollout;
  #foreign?: Dict;
  #legacy = false;
  #lease?: string;
  #forkRows?: Dict[];
  readonly #system: Requests;
  #path?: string;
  #saved = 0;
  #new = true;
  #memoryChanged = false;
  #contextIds = new Set<string>();
  #retention = new Map<string, Retention>();
  retained(item: InputItem) {
    const policy = item.id && this.#retention.get(item.id);
    return policy === "always" || policy === "alwaysInThread";
  }
  inherit(parent: History, fork: boolean) {
    const items = parent.items.filter((i) => {
      const policy = i.id && parent.#retention.get(i.id);
      return (
        policy === "always" ||
        policy === "alwaysInChildren" ||
        (fork && policy !== "alwaysInThread")
      );
    });
    while (items.at(-1)?.type.endsWith("_call")) items.pop();
    this.items = normalize(items);
    // An ephemeral child uses inherited input for the model only. Its
    // public transcript starts with its own assignment.
    if (!this.#path) this.#saved = this.items.length;
    for (const i of this.items) {
      if (!i.id) continue;
      const policy = parent.#retention.get(i.id);
      if (policy) this.#retention.set(i.id, policy);
      if (parent.#contextIds.has(i.id)) this.#contextIds.add(i.id);
    }
  }
  async inject(batch: Injection[], external = false) {
    const ids = new Set(this.items.map((i) => i.id));
    const calls = new Set(this.items.filter(isCall).map((i) => i.call_id));
    const retained: { id: string; retention: Retention }[] = [];
    for (const { item, retention } of batch) {
      if (!item.id || ids.has(item.id))
        throw Error("duplicate or missing response item id");
      ids.add(item.id);
      if (isCall(item)) {
        if (calls.has(item.call_id)) throw Error("duplicate tool call id");
        calls.add(item.call_id);
      }
      if (retention !== "default") retained.push({ id: item.id, retention });
    }
    const at = this.items.length;
    if (external) this.excludeMemory();
    for (const { item } of batch) this.items.push(item);
    try {
      await this.flush(
        retained.length ? { type: "client_injected", retained } : undefined,
      );
    } catch (e) {
      this.items.splice(at);
      throw e;
    }
    for (const { id, retention } of retained)
      this.#retention.set(id, retention);
    await this.#file?.sync();
  }
  isContext(item: InputItem) {
    return typeof item.id === "string" && this.#contextIds.has(item.id);
  }

  // Once any part of a thread opted out or received external content, do
  // not silently opt its history back in on resume, fork or provider change.
  configureMemory(scope?: string) {
    if (this.#new && !this.meta.forked_from_id) {
      if (scope) {
        this.meta.memory_mode = "enabled";
        this.meta.memory_scope = scope;
      }
    } else if (!scope || this.meta.memory_scope !== scope) {
      this.excludeMemory("disabled");
    }
  }
  excludeMemory(mode: "disabled" | "polluted" = "polluted") {
    if (this.meta.memory_mode === "enabled") {
      this.meta.memory_mode = mode;
      this.#memoryChanged = true;
    }
  }
  private constructor(system: Requests, meta: Meta, path?: string) {
    this.#system = system;
    this.meta = meta;
    this.id = meta.id;
    this.#rollout = new Rollout(meta.id);
    this.#path = path;
  }
  get persisted() {
    return !!this.#file;
  }
  get path() {
    return this.#path;
  }
  static async create(
    system: Requests,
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
    const meta: Meta = {
      id,
      timestamp: now,
      cwd: c.root,
      model,
      model_provider: c.provider,
    };
    if (!resume) return new History(system, meta, save ? path : undefined);
    const previous = await findSession(c, resume);
    if (!previous && resume.startIfMissing && !resume.fork)
      return new History(system, meta, save ? path : undefined);
    if (!previous) throw Error("no saved session in this directory");
    const { path: oldPath, ...oldMeta } = previous;
    const history = resume.fork
      ? new History(
          system,
          {
            ...meta,
            model: model || previous.model,
            conversation: previous.conversation,
            thread_source: previous.thread_source,
            title: previous.title,
            memory_mode: previous.memory_mode,
            memory_scope: previous.memory_scope,
            dynamic_tools: previous.dynamic_tools,
            no_environment: previous.no_environment,
            forked_from_id: previous.id,
          },
          save ? path : undefined,
        )
      : new History(system, oldMeta, save ? oldPath : undefined);
    try {
      if (!resume.fork && save) await history.#open(false);
      if (history.#file) await repairTail(oldPath, history.#file);
      const source = await readRows(oldPath);
      const header = source[0]?.payload;
      if (
        !record(header) ||
        header.id !== previous.id ||
        header.cwd !== previous.cwd ||
        header.creator_user_id != null ||
        header.creator_account_id != null ||
        (header.originator !== "cordiact" && !externalHeader(header))
      )
        throw Error("session metadata changed during resume");
      const foreign = externalHeader(header);
      history.#legacy = !foreign && header.history_mode !== "paginated";
      if (!resume.fork) {
        for (const r of source) history.#rollout.observe(r);
        if (foreign) {
          history.#foreign = header;
          history.meta.model = importedModel(source) ?? history.meta.model;
        }
      }
      let rows =
        resume.fork && resume.boundary
          ? forkPrefix(source, resume.boundary)
          : source;
      if (resume.fork && !resume.boundary) {
        const last = rows.findLast(
          (r) =>
            r.type === "event_msg" &&
            record(r.payload) &&
            ["task_started", "task_complete", "turn_aborted"].includes(
              String(r.payload.type),
            ),
        )?.payload;
        // A live parent keeps running. Close its incomplete turn solely in
        // the fork, so it can itself be a stable fork point on later reads.
        if (record(last) && last.type === "task_started")
          rows.push({
            type: "event_msg",
            timestamp: now,
            payload: {
              type: "turn_aborted",
              turn_id: last.turn_id,
              reason: interrupted,
            },
          });
      }
      if (foreign) rows = portable(rows);
      history.#restore(rows);
      if (resume.boundary && !history.savedTurns.length)
        history.meta.title = undefined;
      // A fork retains turn boundaries and compaction records. Its goal,
      // writer lease and temporary grants belong to the new thread only.
      if (resume.fork && save)
        history.#forkRows = rows.filter(
          (r) =>
            r.type !== "session_meta" &&
            !(
              r.type === "event_msg" &&
              record(r.payload) &&
              r.payload.type === "thread_goal_updated"
            ),
        );
      return history;
    } catch (e) {
      await history.close();
      throw e;
    }
  }

  // The pre-port client used a private five-record format with no
  // cli_version. Never claim arbitrary failed official migrations as native.
  static async migrateLegacy(
    system: Requests,
    settings: Settings,
    path: string,
    apply: boolean,
  ) {
    const id = fileName.exec(path.split("/").at(-1)!)?.[1];
    if (!id) return;
    const entry = (await listSessions(settings, 1, id, true))[0];
    if (!entry || entry.path !== path || (await realpath(path)) !== path)
      return;
    const h = new History(system, entry, path);
    try {
      const first = (await readRows(path, true))[0]?.payload;
      if (
        !record(first) ||
        first.originator !== "cordiact" ||
        first.cli_version != null ||
        first.id !== id ||
        first.session_id !== id ||
        typeof first.timestamp !== "string" ||
        !Number.isFinite(Date.parse(first.timestamp)) ||
        typeof first.model !== "string"
      )
        return;
      if (!apply) return { status: "eligible", bytes_processed: 0 };
      await h.#open(false);
      const info = await h.#file!.stat();
      if (info.nlink !== 1) throw Error("invalid legacy session file");
      const [head, ...rows] = await readRows(path, false, true);
      if (!isDeepStrictEqual(first, head?.payload))
        throw Error("rollout changed during migration");
      h.#legacy = true;
      await h.#replace(rows, first as unknown as Meta);
      return {
        status: "migrated",
        bytes_processed: info.size + (await h.#file!.stat()).size,
      };
    } finally {
      await h.close();
    }
  }

  #restore(rows: Dict[]) {
    this.preferences = undefined;
    this.savedTurns.length = 0;
    this.#contextIds.clear();
    this.#retention.clear();
    this.savedTurns.push(...transcript(rows));
    const items: InputItem[] = [];
    this.goal = undefined;
    for (const r of rows) {
      const p = r.payload;
      if (!record(p)) continue;
      if (
        r.type === "event_msg" &&
        (p.type === "task_started" || p.type === "thread_settings") &&
        record(p.preferences) &&
        typeof p.preferences.root === "string" &&
        typeof p.preferences.model === "string"
      ) {
        this.preferences = p.preferences as unknown as TurnPreferences;
      }
      if (
        r.type === "event_msg" &&
        p.type === "memory_mode" &&
        (p.mode === "disabled" || p.mode === "polluted")
      )
        this.meta.memory_mode = p.mode;
      if (
        r.type === "event_msg" &&
        p.type === "task_started" &&
        Array.isArray(p.context_ids)
      )
        for (const id of p.context_ids)
          if (typeof id === "string") this.#contextIds.add(id);
      if (
        r.type === "event_msg" &&
        p.type === "client_injected" &&
        Array.isArray(p.retained)
      )
        for (const entry of p.retained) {
          if (!record(entry) || typeof entry.id !== "string") continue;
          const policy = entry.retention;
          if (
            policy === "always" ||
            policy === "alwaysInThread" ||
            policy === "alwaysInChildren"
          )
            this.#retention.set(entry.id, policy);
        }
      if (
        r.type === "event_msg" &&
        p.type === "context_inputs" &&
        Array.isArray(p.ids)
      )
        for (const id of p.ids)
          if (typeof id === "string") this.#contextIds.add(id);
      if (r.type === "event_msg" && p.type === "thread_goal_updated")
        this.goal =
          record(p.goal) && p.goal.threadId === this.id
            ? (p.goal as unknown as Goal)
            : undefined;
      if (r.type === "response_item" && typeof p.type === "string") {
        const item = record(p.internal_chat_message_metadata_passthrough)
          ? importedItem(r)
          : (p as InputItem);
        if (item) items.push(item);
      }
      if (r.type === "compacted" && Array.isArray(p.replacement_history)) {
        items.length = 0;
        items.push(...(p.replacement_history as InputItem[]));
      }
    }
    this.items = normalize(items);
    this.#saved = Math.min(items.length, this.items.length);
  }

  async #open(fresh: boolean) {
    if (!this.#path || this.#file) return;
    await mkdir(dirname(this.#path), { recursive: true, mode: 0o700 });
    this.#file = await open(
      this.#path,
      constants.O_RDWR |
        constants.O_APPEND |
        constants.O_NOFOLLOW |
        (fresh ? constants.O_CREAT | constants.O_EXCL : 0),
      0o600,
    );
    try {
      await this.#system.call("session/acquire", { path: this.#path });
      this.#lease = this.#path;
      const current = await stat(this.#path, { bigint: true });
      const acquired = await this.#file.stat({ bigint: true });
      if (current.ino !== acquired.ino || current.dev !== acquired.dev)
        throw Error("session changed during resume, retry");
    } catch (e) {
      await this.close();
      throw e;
    }
    this.#new = fresh;
  }

  async flush(event?: Dict) {
    const pending = this.items.slice(this.#saved);
    const visible = this.#activity.length
      ? { type: "visible_activity", items: this.#activity.splice(0) }
      : undefined;
    if (!this.#path) {
      for (const item of pending) {
        if (
          item.type === "message" &&
          !this.isContext(item) &&
          (item.role === "user" || item.role === "assistant")
        )
          this.#temporary.push({
            type: "response_item",
            payload: {
              type: item.type,
              id: item.id,
              role: item.role,
              phase: item.phase,
              content: item.content?.map((part) =>
                part.type === "input_image"
                  ? { type: part.type, image_url: "" }
                  : part.type === "input_audio"
                    ? { type: part.type, audio_url: "" }
                    : part,
              ),
            },
          });
        if (item.type === "reasoning")
          this.#temporary.push({
            type: "response_item",
            payload: {
              type: item.type,
              id: item.id,
              summary: summaryParts(item).map((text) => ({
                type: "summary_text",
                text,
              })),
            },
          });
      }
      if (visible)
        this.#temporary.push({ type: "event_msg", payload: visible });
      if (
        event &&
        ["task_started", "task_complete", "turn_aborted"].includes(
          String(event.type),
        )
      )
        this.#temporary.push({ type: "event_msg", payload: event });
      this.#saved = this.items.length;
      return;
    }
    await this.#open(true);
    if (this.#legacy && !this.#new) {
      const [, ...rows] = await readRows(this.#path, false, true);
      await this.#replace(rows, this.meta);
    }
    const writer = this.#rollout.clone();
    let data = this.#new ? writer.header(this.meta) : "";
    if (this.#new && this.#forkRows)
      for (const dataRow of writer.replay(this.#forkRows, this.#legacy))
        data += dataRow;
    if (this.#memoryChanged && !this.#new)
      data += writer.event({
        type: "memory_mode",
        mode: this.meta.memory_mode,
      });
    if (this.#hidden.length)
      data += writer.event({ type: "context_inputs", ids: this.#hidden });
    const starting = event?.type === "task_started";
    const boundary =
      starting && !event.user_shell_command && pending.at(-1)?.role === "user"
        ? pending.length - 1
        : pending.length;
    for (let i = 0; i < boundary; i++) {
      const item = pending[i]!;
      data += writer.response(item, this.isContext(item));
    }
    if (starting) data += writer.event(event);
    if (boundary < pending.length) {
      const input = pending[boundary]!;
      const display =
        typeof event?.review_hint === "string"
          ? message("user", text("/review " + event.review_hint))
          : undefined;
      data += writer.response(input, false, display);
    }
    if (visible) data += writer.activity(visible.items);
    if (event && !starting) data += writer.event(event);
    if (data) await this.#append(data, writer);
    this.#hidden.length = 0;
    this.#new = false;
    this.#legacy = false;
    this.#forkRows = undefined;
    this.#memoryChanged = false;
    this.#saved = this.items.length;
  }
  async #append(data: string, writer: Rollout) {
    const file = this.#file!;
    const before = await file.stat();
    try {
      await file.appendFile(data);
    } catch (e) {
      // Only the lease holder may roll back a torn batch. Keep the sequence
      // numbers and saved index unchanged on failure.
      await file.truncate(before.size).catch(() => this.close());
      throw e;
    }
    this.#rollout = writer;
  }
  // Keep the old inode locked until a fully synced, already locked replacement
  // is visible. session/release uses the original acquisition key even after a
  // rename. At no point can a second process acquire the live history.
  async #replace(rows: Dict[], meta: Meta) {
    if (!this.#path || !this.#file || !this.#lease)
      throw Error("missing writable session");
    const dir = dirname(this.#path);
    const tmp = join(dir, ".rewrite-" + randomUUIDv7() + ".jsonl");
    const file = await open(
      tmp,
      constants.O_RDWR |
        constants.O_CREAT |
        constants.O_EXCL |
        constants.O_APPEND |
        constants.O_NOFOLLOW,
      0o600,
    );
    const old = this.#file;
    const writer = new Rollout(this.id);
    const lease = this.#lease;
    let locked = false;
    try {
      await this.#system.call("session/acquire", { path: tmp });
      locked = true;
      await file.appendFile(
        this.#foreign
          ? writer.copy({
              type: "session_meta",
              timestamp: this.#foreign.timestamp,
              payload: { ...this.#foreign, name: meta.name },
            })
          : writer.header(meta),
      );
      for (const line of writer.replay(rows, this.#legacy))
        await file.appendFile(line);
      await file.sync();
      const current = await stat(this.#path, { bigint: true });
      const acquired = await old.stat({ bigint: true });
      if (current.dev !== acquired.dev || current.ino !== acquired.ino)
        throw Error("history replaced by another process");
      if (this.#legacy) {
        const backup = join(
          dir,
          ".legacy-" + this.id + "-" + randomUUIDv7() + ".bak",
        );
        await link(this.#path, backup);
        try {
          await rename(tmp, this.#path);
        } catch (e) {
          await unlink(backup).catch(() => {});
          throw e;
        }
      } else await rename(tmp, this.#path);
    } catch (e) {
      await file.close().catch(() => {});
      if (locked)
        await this.#system
          .call("session/release", { path: tmp })
          .catch(() => {});
      await unlink(tmp).catch(() => {});
      throw e;
    }
    this.#file = file;
    this.#legacy = false;
    this.#rollout = writer;
    this.#lease = tmp;
    Object.assign(this.meta, meta);
    await old.close().catch(() => {});
    await this.#system.call("session/release", {
      path: lease,
      transfer_to: tmp,
    });
    const directory = await open(dir, "r").catch(() => undefined);
    if (directory) {
      try {
        await directory.sync().catch(() => {});
      } finally {
        await directory.close();
      }
    }
  }

  // Keep startup defaults in the same atomically replaced, locked header
  // as the name. Model turn preferences live on their own turn boundaries.
  async saveDefaults(model: string, conversation: ConversationDefaults) {
    // Do not rewrite an upstream file just by opening it on another host.
    if (this.#foreign) {
      this.meta.model = model;
      this.meta.conversation = conversation;
      return;
    }
    const saved = Object.fromEntries(
      Object.entries(conversation).filter(([, v]) => v !== undefined),
    );
    if (
      this.meta.model === model &&
      isDeepStrictEqual(this.meta.conversation, saved)
    )
      return;
    const next = { ...this.meta, model, conversation: saved };
    if (this.#path && this.#file) {
      const [, ...rows] = await readRows(this.#path);
      await this.#replace(rows, next);
    } else Object.assign(this.meta, next);
  }

  async selectEnvironment(disabled: boolean) {
    if (disabled === !!this.meta.no_environment) return;
    const next = { ...this.meta, no_environment: disabled || undefined };
    if (this.#path && this.#file) {
      const [, ...rows] = await readRows(this.#path);
      await this.#replace(rows, next);
    } else Object.assign(this.meta, next);
  }

  async name(value: string) {
    const name = value.trim();
    if (!name || name.length > 256 || /[\x00-\x1f\x7f-\x9f]/.test(name))
      throw Error("invalid thread name");
    if (!this.#path)
      throw Error("ephemeral threads do not support thread/name/set");
    if (!this.#file) {
      this.meta.name = name;
      await this.flush();
    } else {
      const [, ...rows] = await readRows(this.#path);
      await this.#replace(rows, { ...this.meta, name });
    }
  }

  async turns() {
    if (!this.#file || !this.#path)
      return [...this.savedTurns, ...transcript(this.#temporary)];
    const rows = await readRows(this.#path);
    return transcript(this.#foreign ? portable(rows) : rows);
  }

  async revert(beforeTurnId: string) {
    if (!this.#path)
      throw Error("ephemeral threads do not support thread/revert");
    if (!this.#file) throw Error("turn not found: " + beforeTurnId);
    const rows = await readRows(this.#path);
    const { cut, input } = startOfTurn(rows, beforeTurnId);
    const prefix = rows.slice(1, cut);
    const first = !prefix.some(
      (r) =>
        r.type === "event_msg" &&
        record(r.payload) &&
        r.payload.type === "task_started",
    );
    const meta = { ...this.meta, title: first ? undefined : this.meta.title };
    await this.#replace(prefix, meta);
    this.#restore(this.#foreign ? portable(prefix) : prefix);
    return input;
  }
  async saveGoal() {
    await this.flush({ type: "thread_goal_updated", goal: this.goal ?? null });
  }
  async start(
    input: InputItem,
    turn: string,
    reviewHint?: string,
    injections: InputItem[] = [],
    planMode?: boolean,
    preferences?: TurnPreferences,
  ) {
    if (preferences) this.preferences = preferences;
    const refreshTitle = !!this.#file && !this.meta.title;
    if (!this.meta.title)
      this.meta.title =
        reviewHint ??
        input.content
          ?.flatMap((v) => (v.type === "input_text" ? [v.text] : []))
          .join(" ")
          .replace(/\s+/g, " ")
          .slice(0, 100);
    if (refreshTitle && this.#path && this.meta.title) {
      const [, ...rows] = await readRows(this.#path);
      await this.#replace(rows, this.meta);
    }
    this.items.push(input);
    await this.flush({
      type: "task_started",
      turn_id: turn,
      review_hint: reviewHint,
      plan_mode: planMode || undefined,
      preferences,
      context_ids: injections.length ? injections.map((i) => i.id) : undefined,
    });
    if (injections.length) {
      for (const item of injections) if (item.id) this.#contextIds.add(item.id);
      this.items.push(...injections);
      await this.flush();
    }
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
    if (this.#file) {
      const writer = this.#rollout.clone();
      await this.#append(
        writer.entry("compacted", {
          message: summary,
          replacement_history: replacement,
        }),
        writer,
      );
    }
    this.items = replacement;
    this.#saved = replacement.length;
  }
  async close() {
    try {
      await this.#file?.close();
    } finally {
      if (this.#lease)
        await this.#system
          .call("session/release", { path: this.#lease })
          .catch(() => {});
      this.#lease = undefined;
      this.#file = undefined;
    }
  }
}
