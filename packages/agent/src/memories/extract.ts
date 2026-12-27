// OpenAI Codex rust-v0.180.0 memories/write/src/{phase1,phase1_output,
// rollout_input,storage}.rs (Apache-2.0).
import { lstat } from "node:fs/promises";
import { modelInfo } from "../assets.ts";
import { listSessions, readRows, type Summary } from "../loop/history.ts";
import {
  object,
  record,
  string,
  textOf,
  type Dict,
  type InputItem,
} from "../types.ts";
import {
  render,
  selectModel,
  template,
  worker,
  type Pipeline,
} from "./model.ts";
import { now } from "./store.ts";
import { clip } from "./tools.ts";

function schema(v2: boolean) {
  const properties: Dict = {
    rollout_summary: { type: "string" },
    rollout_slug: { type: v2 ? "string" : ["string", "null"] },
  };
  if (!v2) properties.raw_memory = { type: "string" };
  return {
    type: "object",
    properties,
    required: Object.keys(properties),
    additionalProperties: false,
  };
}

// Prioritize actual user messages, final answers, commentary and then tool
// receipts. Drop images, encrypted reasoning, injected context and UI events.
export function evidence(rows: Dict[], limit: number) {
  const items: { tier: number; value: string; include?: boolean }[] = [];
  const humanReplies = new Set<string>();
  for (const row of rows) {
    if (row.type !== "response_item" || !record(row.payload)) continue;
    const i = row.payload as InputItem;
    let tier = 5,
      value = "";
    if (i.type === "message" && ["assistant", "user"].includes(i.role ?? "")) {
      value = textOf(i);
      if (!value) continue;
      if (i.role === "user") {
        if (
          /^<(environment_context|permissions|skills_instructions)>/.test(value)
        )
          continue;
        tier = value.startsWith("<subagent_notification>") ? 2 : 0;
      } else tier = i.phase === "commentary" ? 3 : 1;
      value = i.role + ": " + value;
    } else if (i.type === "function_call" || i.type === "custom_tool_call") {
      if (i.name === "request_user_input" && i.call_id)
        humanReplies.add(i.call_id);
      value = `${i.namespace ? i.namespace + "." : ""}${i.name}: ${i.arguments ?? i.input ?? ""}`;
    } else if (
      i.type === "function_call_output" ||
      i.type === "custom_tool_call_output"
    ) {
      const body =
        typeof i.output === "string"
          ? i.output
          : Array.isArray(i.output)
            ? i.output
                .flatMap((c) =>
                  record(c) && typeof c.text === "string" ? [c.text] : [],
                )
                .join("\n")
            : "";
      const human = i.call_id && humanReplies.has(i.call_id);
      if (human) tier = 0;
      value = (human ? "Human reply: " : "tool output: ") + clip(body, 7904);
    }
    if (value) items.push({ tier, value: clip(value, 9904) + "\n" });
  }
  let room = limit;
  for (const row of items.toReversed().sort((a, b) => a.tier - b.tier)) {
    const size = Buffer.byteLength(row.value);
    if (size + 48 > room) continue;
    room -= size + 48;
    row.include = true;
  }
  let gap = false,
    body = "";
  for (const item of items) {
    if (item.include) body += item.value;
    else if (!gap) body += "[... response items omitted ...]\n";
    gap = !item.include;
  }
  return body;
}

export function filename(id: string, slug: string) {
  const date = new Date(Number.parseInt(id.slice(0, 13).replace("-", ""), 16))
    .toISOString()
    .slice(0, 19)
    .replaceAll(":", "-");
  const alphabet =
    "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ";
  let seed = Number.parseInt(id.slice(-8), 16);
  let short = "";
  for (let i = 0; i < 4; i++) {
    short = alphabet[seed % 62] + short;
    seed = Math.floor(seed / 62);
  }
  const suffix = slug
    .replace(/[^a-zA-Z0-9]/gu, "_")
    .toLowerCase()
    .slice(0, 60)
    .replace(/_+$/, "");
  return (
    "rollout_summaries/" +
    date +
    "-" +
    short +
    (suffix ? "-" + suffix : "") +
    ".md"
  );
}
async function revision(path: string) {
  const stat = await lstat(path, { bigint: true });
  if (!stat.isFile() || stat.size > 8388608n) return;
  return stat.mtimeNs + "-" + stat.size;
}
async function extract(p: Pipeline, entry: Summary, key: string) {
  const { workspace: w, signal, state } = p;
  const { id, path } = entry;
  const v2 = w.config.version === "v2";
  // The same advisory lock guards resume, fork recovery and memory reads.
  try {
    await state.system.call("session/acquire", { path });
  } catch {
    return;
  }
  let rows: Dict[];
  try {
    if ((await revision(path)) !== key) return;
    rows = await readRows(path);
  } finally {
    await state.system.call("session/release", { path });
  }
  if (
    rows.some(
      (r) =>
        r.type === "event_msg" &&
        record(r.payload) &&
        r.payload.type === "memory_mode" &&
        r.payload.mode !== "enabled",
    )
  ) {
    w.save({ id, revision: key, path: "", summary: "", raw: "" });
    return;
  }
  const budget = Math.floor(
    0.7 *
      4 *
      (modelInfo(selectModel(p, true), state.settings).context_window ||
        150000),
  );
  const body = evidence(rows, budget);
  if (!body) {
    w.save({ id, revision: key, path: "", summary: "", raw: "" });
    return;
  }
  const [safe] = await w.sanitize(body);
  const input = render(template(w, "stage_one_input"), {
    rollout_contents: safe!,
    rollout_path: path,
    rollout_cwd: entry.cwd,
    rollout_git_branch: "unknown",
  });
  const format = schema(v2);
  const result = object(
    JSON.parse(
      await worker(p, template(w, "stage_one_system"), input, {
        schema: format,
      }),
    ),
  );
  if (Object.keys(result).some((k) => !Object.hasOwn(format.properties, k)))
    throw Error("unexpected extraction field");
  const [summary, slug, raw] = await w.sanitize(
    string(result.rollout_summary),
    !v2 && result.rollout_slug == null ? "" : string(result.rollout_slug),
    v2 ? "" : string(result.raw_memory),
  );
  signal.throwIfAborted();
  if ((await revision(path)) !== key) return;
  const updated = new Date(entry.updatedAt! * 1000).toISOString();
  const header = `thread_id: ${id}\nupdated_at: ${updated}\nrollout_path: ${path}\ncwd: ${entry.cwd}\n\n`;
  w.save({
    id,
    revision: key,
    path: filename(id, slug!),
    summary: summary?.trim()
      ? header + clip(summary, v2 ? 9000 : 64000) + "\n"
      : "",
    raw: clip(raw!, 128000),
  });
}

export async function phaseOne(p: Pipeline) {
  const { state, workspace: w, scope, signal } = p;
  const c = w.config;
  const sessions = await listSessions(state.settings, 5000);
  const candidates: { entry: Summary; key: string }[] = [];
  for (const entry of sessions.sort((a, b) => b.updatedAt! - a.updatedAt!)) {
    signal.throwIfAborted();
    if (
      entry.id === state.history.id ||
      entry.source === "exec" ||
      entry.memory_scope !== scope ||
      entry.memory_mode !== "enabled" ||
      entry.model_provider !== state.settings.provider
    )
      continue;
    const age = now() - entry.updatedAt!;
    if (
      age < c.min_rollout_idle_hours * 3600 ||
      age > c.max_rollout_age_days * 86400
    )
      continue;
    const key = await revision(entry.path).catch(() => undefined);
    if (!key || !w.ready(entry.id, key)) continue;
    candidates.push({ entry, key });
    if (candidates.length >= c.max_rollouts_per_startup) break;
  }
  let failed = false;
  const tasks = Array.from(
    { length: Math.min(8, candidates.length) },
    async () => {
      for (;;) {
        const job = candidates.shift();
        if (!job || signal.aborted) return;
        try {
          await extract(p, job.entry, job.key);
        } catch {
          if (signal.aborted) return;
          failed = true;
          w.failed(job.entry.id, job.key);
        }
      }
    },
  );
  const results = await Promise.allSettled(tasks);
  if (results.some((r) => r.status === "rejected")) failed = true;
  if (failed) state.interaction.notice("部分记忆提取未完成，一小时后可重试。");
}
