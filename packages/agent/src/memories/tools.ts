// OpenAI Codex rust-v0.180.0 ext/memories/src/{tools,local} (Apache-2.0).
import { assets } from "../assets.ts";
import type { Turn } from "../turn.ts";
import { object, integer, string, type Dict } from "../types.ts";
import { functionSpec, type Definition } from "../tools/router.ts";
import type { Files, Workspace } from "./store.ts";

// Keep UTF-8 fragments whole, including when the limit cuts through a CJK character.
export function* fragments(content: string, limit = 8900) {
  const bytes = Buffer.from(content);
  let start = 0;
  while (start < bytes.length) {
    let end = Math.min(start + limit, bytes.length);
    while (end > start && (bytes[end]! & 0xc0) === 0x80) end--;
    if (end === start) break;
    yield bytes.toString("utf8", start, end);
    start = end;
  }
}
export function clip(value: string, bytes: number): string {
  return fragments(value, bytes).next().value || "";
}

function pathArg(value: unknown) {
  if (value == null) return null;
  const raw = string(value, "path");
  if (raw.startsWith("/") || raw.includes("\0"))
    throw Error("path must stay within the memories root");
  const path = raw.replace(/\/+$/, "");
  if (!path || path === ".") return "";
  if (path.split("/").some((part) => !part || part.startsWith(".")))
    throw Error("path must stay within the memories root");
  return path;
}

function bounds(args: Dict, cap: number) {
  const cursor = string(args.cursor ?? "0", "cursor");
  if (!/^\d+$/.test(cursor)) throw Error("invalid cursor");
  const start = integer(Number(cursor), 0);
  const limit = Math.min(integer(args.max_results, cap, 1), cap);
  return { start, limit };
}
function page(start: number, count: number, more: boolean) {
  return { next_cursor: more ? String(start + count) : null, truncated: more };
}
function read(files: Files, path: string, args: Dict) {
  const value = files.get(path);
  if (value === undefined) throw Error("not a memory file");
  const offset = integer(args.line_offset, 1, 1);
  const max = integer(args.max_lines, Number.MAX_SAFE_INTEGER, 1);
  const lines = value.split("\n");
  if (offset > lines.length) throw Error("line offset exceeds file length");
  const last = offset - 1 + max;
  const remaining =
    lines.slice(offset - 1, last).join("\n") +
    (last < lines.length ? "\n" : "");
  const content = clip(remaining, 80000);
  return {
    path,
    start_line_number: offset,
    content,
    truncated: content !== lines.slice(offset - 1).join("\n"),
  };
}

function search(files: Files, keys: string[], path: string | null, args: Dict) {
  if (
    !Array.isArray(args.queries) ||
    !args.queries.length ||
    args.queries.length > 128
  )
    throw Error("invalid queries");
  const queries = args.queries.map((q) => string(q, "query"));
  const mode = object(args.match_mode ?? { type: "any" });
  if (
    !["any", "all_on_same_line", "all_within_lines"].includes(string(mode.type))
  )
    throw Error("invalid search mode");
  const window =
    mode.type === "all_within_lines" ? integer(mode.line_count, 1, 1) : 1;
  const context = integer(args.context_lines, 0);
  const { start, limit } = bounds(args, 200);
  const normalize = (s: string) => {
    if (args.case_sensitive === false) s = s.toLowerCase();
    return args.normalized ? s.replace(/[^\p{L}\p{N}]/gu, "") : s;
  };
  const terms = queries.map(normalize);
  if (terms.some((t) => !t.trim())) throw Error("empty search term");
  const matches: Dict[] = [];
  let count = 0,
    bytes = 0;
  // Keep the shortest complete window for each ending line. Each term's
  // most recent match determines the last possible start of a complete window.
  outer: for (const key of keys) {
    const lines = files.get(key)!.split(/\r?\n/);
    if (lines.at(-1) === "") lines.pop();
    const seen = terms.map(() => -1);
    let previous = -1;
    for (let i = 0; i < lines.length; i++) {
      const line = normalize(lines[i]!);
      const hits = terms.map((term, n) => {
        if (!line.includes(term)) return false;
        seen[n] = i;
        return true;
      });
      if (!hits.some(Boolean)) continue;
      const first = mode.type === "any" ? i : Math.min(...seen);
      if (first <= previous || i - first >= window) continue;
      previous = first;
      if (count++ < start) continue;
      if (matches.length >= limit || bytes >= 80000) break outer;
      const from = Math.max(0, first - context);
      const content = clip(
        lines.slice(from, i + context + 1).join("\n"),
        80000,
      );
      bytes += Buffer.byteLength(content);
      matches.push({
        path: key,
        match_line_number: first + 1,
        content_start_line_number: from + 1,
        content,
        matched_queries: queries.filter(
          (_, n) => mode.type !== "any" || hits[n],
        ),
      });
    }
  }
  if (start > count) throw Error("cursor exceeds result count");
  return {
    queries,
    match_mode: mode,
    path,
    matches,
    ...page(start, matches.length, count > start + matches.length),
  };
}

export function lookup(files: Files, name: string, args: Dict) {
  const path = pathArg(args.path);
  if (name === "read") return read(files, path ?? "", args);
  const keys = [...files.keys()]
    .filter((key) => !path || key === path || key.startsWith(path + "/"))
    .sort();
  if (path && !keys.length) throw Error("memory path not found");
  if (name === "search") return search(files, keys, path, args);
  if (name !== "list") throw Error("unknown memory tool");
  const { start, limit } = bounds(args, 2000);
  const dirs = new Map<string, string>();
  for (const key of keys) {
    const end = key.indexOf("/", path ? path.length + 1 : 0);
    dirs.set(end < 0 ? key : key.slice(0, end), end < 0 ? "file" : "directory");
  }
  if (start > dirs.size) throw Error("cursor exceeds result count");
  const entries = [...dirs.entries()]
    .slice(start, start + limit)
    .map(([path, entry_type]) => ({ path, entry_type }));
  return {
    path,
    entries,
    ...page(start, entries.length, start + entries.length < dirs.size),
  };
}
const reply = (value: unknown) => ({ value, output: JSON.stringify(value) });
function registry(
  turn: Turn,
  workspace: Workspace,
  getFiles: () => Files,
  consolidate = false,
): Definition[] {
  return assets.memories.tools!.flatMap((spec) => {
    const name = spec.name!;
    const note = name === "add_ad_hoc_note";
    if (note && (consolidate || !workspace.config.generate_memories)) return [];
    return [
      {
        spec: turn.code ? { ...spec, name: "memories__" + name } : spec,
        namespace: turn.code ? undefined : "memories",
        parallel: !note,
        deferred:
          !turn.code && !consolidate && !workspace.config.dedicated_tools,
        async run(raw: unknown) {
          const args = object(raw);
          const allowed = object(object(spec.parameters).properties);
          if (Object.keys(args).some((k) => !Object.hasOwn(allowed, k)))
            throw Error("invalid memory arguments");
          if (note) {
            await workspace.addNote(string(args.filename), string(args.note));
            return reply({});
          }
          const result = lookup(getFiles(), name, args);
          if (!consolidate) {
            const paths = new Set<string>();
            if ("content" in result) paths.add(result.path);
            if ("matches" in result)
              for (const m of result.matches) paths.add(string(m.path));
            workspace.use(paths);
          }
          return reply(result);
        },
      },
    ];
  });
}
export function memoryTools(turn: Turn): Definition[] {
  const memory = turn.state.memory;
  if (
    !memory ||
    turn.state.path !== "/root" ||
    turn.options.reviewerFor ||
    !memory.workspace.config.use_memories
  )
    return [];
  const w = memory.workspace;
  if (!w.config.dedicated_tools && !memory.instructions.length) return [];
  return registry(turn, w, () => new Map([...w.snapshot(), ...w.notes()]));
}

export function consolidationTools(
  turn: Turn,
  workspace: Workspace,
  files: Files,
  written: Set<string>,
): Definition[] {
  const defs = registry(turn, workspace, () => files, true);
  defs.push({
    spec: functionSpec(
      "write_memory",
      "Replace a generated Markdown file in the virtual memory workspace. Use a relative path. No other files are writable.",
      { path: { type: "string" }, content: { type: "string" } },
      ["path", "content"],
    ),
    run: async (input) => {
      const args = object(input);
      const name = string(args.path);
      const value = string(args.content);
      const v2 = workspace.config.version === "v2";
      if (
        name !== "memory_summary.md" &&
        (v2 || !/^(?:MEMORY\.md|skills\/[a-z0-9-]+\/SKILL\.md)$/.test(name))
      )
        throw Error("only generated memory outputs are writable");
      if (
        (name === "memory_summary.md" &&
          v2 &&
          Buffer.byteLength(value) >= 10000) ||
        Buffer.byteLength(value) > 256000
      )
        throw Error("memory file exceeds the byte limit");
      const [safe] = await workspace.sanitize(value);
      files.set(name, safe!);
      written.add(name);
      return reply({ bytes: Buffer.byteLength(safe!) });
    },
  });
  return defs;
}
