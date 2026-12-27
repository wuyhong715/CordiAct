// Port of OpenAI Codex rust-v0.180.0 history/src/lib.rs, rollout/src/recorder
// and protocol/src/{items,protocol}.rs. Ordinals describe physical rows, while
// history_sequence counts only model-visible inputs and outputs.
import { randomUUIDv7 } from "node:crypto";
import { fileURLToPath, pathToFileURL } from "node:url";
import { quote } from "./activities.ts";
import { assets } from "../assets.ts";
import {
  record,
  summaryParts,
  type Dict,
  type InputItem,
  type Item,
} from "../types.ts";

export function externalHeader(p: Dict) {
  if (p.originator === "cordiact") return false;
  // Only plain, local root threads placed in the selected home. Never claim
  // an account-bound thread, attached task, or archived agent as a local root.
  return (
    typeof p.cli_version === "string" &&
    typeof p.originator === "string" &&
    typeof p.timestamp === "string" &&
    Number.isFinite(Date.parse(p.timestamp)) &&
    !p.creator_user_id &&
    !p.creator_account_id &&
    !p.attached_thread &&
    p.session_id === p.id &&
    !p.parent_thread_id &&
    !p.history_base &&
    !p.agent_path &&
    p.subagent_history_start_ordinal == null &&
    !["subagent", "guardian_review", "memory_consolidation"].includes(
      String(p.thread_source),
    ) &&
    (typeof p.source === "string" ||
      p.source == null ||
      (record(p.source) && typeof p.source.custom === "string"))
  );
}

export function userRow(row: Dict) {
  const p = row.payload;
  if (
    row.type !== "response_item" ||
    !record(p) ||
    p.type !== "message" ||
    p.role !== "user"
  )
    return false;
  if (record(row.metadata) && row.metadata.user_input_order != null)
    return true;
  const data = p.internal_chat_message_metadata_passthrough;
  if (record(data) && Array.isArray(data.content_item_kinds))
    return data.content_item_kinds.some(
      (k) => typeof k === "string" && k.startsWith("user."),
    );
  if (record(row.metadata) && "history_sequence" in row.metadata) return false;
  // Pre-metadata rollouts can still contain generated user-role envelopes.
  const first = Array.isArray(p.content) ? p.content[0] : undefined;
  return !(
    record(first) &&
    typeof first.text === "string" &&
    /^(?:<environment_context>|<permissions instructions>|<user_shell_command>|# AGENTS\.md instructions for )/.test(
      first.text,
    )
  );
}

// Local developer instructions and environment messages are rebuilt from the
// current trusted workspace. Do not forward another host's account metadata.
export function importedItem(row: Dict): InputItem | undefined {
  if (!record(row.payload)) return;
  const { internal_chat_message_metadata_passthrough: _, ...p } = row.payload;
  if (
    typeof p.type !== "string" ||
    ![
      "message",
      "reasoning",
      "function_call",
      "function_call_output",
      "custom_tool_call",
      "custom_tool_call_output",
      "tool_search_call",
      "tool_search_output",
      "web_search_call",
      "image_generation_call",
      "compaction",
    ].includes(p.type)
  )
    return;
  if (p.type === "message") {
    if (p.role !== "assistant" && !userRow(row)) return;
    if (
      !Array.isArray(p.content) ||
      !p.content.every((c) => record(c) && typeof c.type === "string")
    )
      return;
  }
  return p as InputItem;
}

export function firstPrompt(rows: Dict[]) {
  const user = rows.find(userRow)?.payload;
  if (record(user) && Array.isArray(user.content))
    return user.content
      .flatMap((c) =>
        record(c) && c.type === "input_text" && typeof c.text === "string"
          ? [c.text]
          : [],
      )
      .join(" ")
      .replace(/\s+/g, " ")
      .slice(0, 100);
}

// A disk item from another client is display-only. Discard executable
// arguments, hidden reasoning, and provider credentials in public views.
export function importedActivity(item: Dict): Item | undefined {
  if (typeof item.id !== "string") return;
  const { id, status } = item;
  if (
    item.type === "CommandExecution" &&
    Array.isArray(item.command) &&
    item.command.every((s) => typeof s === "string")
  ) {
    let cwd = "";
    if (typeof item.cwd === "string")
      try {
        cwd = item.cwd.startsWith("file:") ? fileURLToPath(item.cwd) : item.cwd;
      } catch {}
    const command = item.command.map(quote).join(" ");
    const raw =
      item.command.length === 3 && /^-[cl]+$/.test(item.command[1]!)
        ? item.command[2]
        : item.command.join(" ");
    return {
      type: "command_execution",
      id,
      command,
      cwd,
      status,
      processId: item.process_id,
      userShell: item.source === "user_shell" ? raw : undefined,
      aggregated_output: item.aggregated_output,
      exit_code: item.exit_code,
    };
  }
  if (item.type === "FileChange" && record(item.changes))
    return {
      type: "file_change",
      id,
      status,
      changes: Object.entries(item.changes).map(([path, v]) => ({
        path,
        kind: record(v) ? v.type : "update",
      })),
    };
  if (item.type === "McpToolCall")
    return {
      type: "mcp_tool_call",
      id,
      status,
      server: item.server,
      tool: item.tool,
    };
  if (item.type === "WebSearch")
    return { type: "web_search", id, status: "completed", query: item.query };
}

function completed(item: InputItem, thread: string, turn: string, now: number) {
  if (item.type === "reasoning") {
    const summary = summaryParts(item);
    if (summary.length)
      return {
        type: "item_completed",
        thread_id: thread,
        turn_id: turn,
        item: {
          type: "Reasoning",
          id: item.id ?? randomUUIDv7(),
          summary_text: summary,
          raw_content: [],
        },
        started_at_ms: now,
        completed_at_ms: now,
      };
  }
  if (item.type !== "message" || !item.content?.length) return;
  const id = item.id ?? randomUUIDv7();
  let detail: Dict;
  if (item.role === "user") {
    const content: Dict[] = [];
    for (const part of item.content) {
      if (part.type === "input_text")
        content.push({ type: "text", text: part.text, text_elements: [] });
      if (part.type === "input_image")
        content.push({
          type: "image",
          ...("file_id" in part
            ? { file_id: part.file_id }
            : { url: part.image_url }),
          detail: part.detail,
        });
      if (part.type === "input_audio")
        content.push({
          type: "audio",
          ...("file_id" in part
            ? { file_id: part.file_id }
            : { url: part.audio_url }),
        });
    }
    if (!content.length) return;
    detail = { type: "UserMessage", id, content };
  } else if (item.role === "assistant") {
    const content = item.content.flatMap((c) =>
      c.type === "output_text" || c.type === "input_text"
        ? [{ type: "Text", text: c.text }]
        : [],
    );
    if (!content.length) return;
    detail = { type: "AgentMessage", id, content, phase: item.phase };
  } else return;
  return {
    type: "item_completed",
    thread_id: thread,
    turn_id: turn,
    item: detail,
    started_at_ms: now,
    completed_at_ms: now,
  };
}

export class Rollout {
  #at?: number;
  #ordinal = 0;
  #sequence = 0;
  #sampled = 0;
  #turn?: string;
  #order = 0;
  #started = 0;
  readonly thread: string;
  constructor(thread: string) {
    this.thread = thread;
  }
  clone() {
    const next = new Rollout(this.thread);
    next.#ordinal = this.#ordinal;
    next.#sequence = this.#sequence;
    next.#sampled = this.#sampled;
    next.#turn = this.#turn;
    next.#started = this.#started;
    next.#order = this.#order;
    return next;
  }
  observe(row: Dict) {
    const p = row.payload;
    if (row.type === "event_msg" && record(p)) {
      if (p.type === "task_started" && typeof p.turn_id === "string") {
        this.#turn = p.turn_id;
        this.#order = 0;
        this.#started = Date.parse(String(row.timestamp));
      } else if (p.type === "task_complete" || p.type === "turn_aborted")
        this.#turn = undefined;
    }
    if (row.type === "response_item") {
      const meta = record(row.metadata) ? row.metadata : {};
      this.#sequence =
        typeof meta.history_sequence === "number"
          ? Math.max(meta.history_sequence, this.#sequence + 1)
          : this.#sequence + 1;
      if (typeof meta.sampled_through_sequence === "number")
        this.#sampled = meta.sampled_through_sequence;
      if (typeof meta.user_input_order === "number")
        this.#order = meta.user_input_order + 1;
    }
    this.#ordinal = Math.max(
      this.#ordinal + 1,
      typeof row.ordinal === "number" ? row.ordinal + 1 : 0,
    );
  }
  copy(row: Dict) {
    let payload = row.payload;
    if (
      record(payload) &&
      ((row.type === "event_msg" &&
        (payload.type === "item_completed" ||
          payload.type === "thread_settings_applied")) ||
        row.type === "token_usage_record")
    )
      payload = {
        ...payload,
        thread_id: this.thread,
        ...(row.type === "token_usage_record"
          ? { session_id: this.thread }
          : {}),
      };
    if (
      row.type === "event_msg" &&
      record(payload) &&
      payload.type === "turn_aborted" &&
      !["interrupted", "replaced", "review_ended", "budget_limited"].includes(
        String(payload.reason),
      )
    )
      payload = { ...payload, detail: payload.reason, reason: "interrupted" };
    const value = { ...row, ordinal: this.#ordinal, payload };
    this.observe(value);
    return JSON.stringify(value) + "\n";
  }
  entry(type: string, payload: unknown, metadata?: Dict) {
    return this.copy({
      timestamp: new Date(this.#at ?? Date.now()).toISOString(),
      type,
      payload,
      metadata,
    });
  }
  header(meta: {
    source?: string;
    cwd: string;
    timestamp: string;
    thread_source?: string;
  }) {
    return this.copy({
      timestamp: meta.timestamp,
      type: "session_meta",
      payload: {
        ...meta,
        session_id: this.thread,
        originator: "cordiact",
        source: meta.source ?? "cli",
        thread_source: meta.thread_source ?? "user",
        cli_version: assets.codex,
        account_scoped: true,
        runtime_workspace_roots: [meta.cwd],
        history_mode: "paginated",
      },
    });
  }
  // Old native logs put the original user message just before task_started
  // and omitted item_completed. Preserve the original timestamps and all
  // client-only events when materializing a paginated fork or migration.
  *replay(rows: Dict[], legacy = false) {
    const hidden = new Set<string>();
    const time = (row: Dict) => {
      const n = Date.parse(String(row.timestamp));
      if (!Number.isFinite(n)) throw Error("invalid rollout timestamp");
      return n;
    };
    try {
      for (let i = 0; i < rows.length; i++) {
        const r = rows[i]!;
        const p = r.payload;
        if (!legacy || !record(p) || r.ordinal != null) {
          yield this.copy(r);
          continue;
        }
        this.#at = time(r);
        if (
          r.type === "event_msg" &&
          (p.type === "task_started" || p.type === "context_inputs")
        ) {
          const ids = p.type === "task_started" ? p.context_ids : p.ids;
          if (Array.isArray(ids))
            for (const id of ids) if (typeof id === "string") hidden.add(id);
        }
        if (r.type === "response_item" && typeof p.type === "string") {
          const next = rows[i + 1];
          const start =
            next?.type === "event_msg" &&
            record(next.payload) &&
            next.payload.type === "task_started"
              ? next.payload
              : undefined;
          let display: InputItem | undefined;
          if (start && next && !start.user_shell_command && userRow(r)) {
            i++;
            this.#at = time(next!);
            if (Array.isArray(start.context_ids))
              for (const id of start.context_ids)
                if (typeof id === "string") hidden.add(id);
            yield this.event(start);
            if (typeof start.review_hint === "string")
              display = {
                type: "message",
                role: "user",
                content: [
                  { type: "input_text", text: "/review " + start.review_hint },
                ],
              };
          }
          yield this.response(
            p as InputItem,
            typeof p.id === "string" && hidden.has(p.id),
            display,
          );
        } else if (r.type === "event_msg") {
          yield this.event(p);
        } else yield this.copy(r);
      }
    } finally {
      this.#at = undefined;
    }
  }
  event(payload: Dict) {
    const now = this.#at ?? Date.now();
    if (payload.type === "task_started") {
      payload = {
        ...payload,
        root_turn_id: payload.turn_id,
        started_at: Math.floor(now / 1000),
        collaboration_mode_kind: payload.plan_mode ? "plan" : "default",
      };
    } else if (
      payload.type === "task_complete" ||
      payload.type === "turn_aborted"
    ) {
      const start = this.#started || now;
      payload = {
        ...payload,
        root_turn_id: payload.turn_id,
        started_at: Math.floor(start / 1000),
        completed_at: Math.floor(now / 1000),
        duration_ms: Math.max(0, now - start),
      };
    }
    return this.entry("event_msg", payload);
  }
  activity(activities: Item[]) {
    const other: Item[] = [];
    let data = "";
    for (const item of activities) {
      if (
        !this.#turn ||
        item.type !== "command_execution" ||
        typeof item.command !== "string" ||
        !Array.isArray(item.argv) ||
        typeof item.cwd !== "string"
      ) {
        other.push(item);
        continue;
      }
      const command = item.argv[2] ?? item.command;
      const now = this.#at ?? Date.now();
      const duration =
        typeof item.durationMs === "number"
          ? Math.max(0, Math.floor(item.durationMs))
          : 0;
      data += this.event({
        type: "item_completed",
        thread_id: this.thread,
        turn_id: this.#turn,
        started_at_ms: now - duration,
        completed_at_ms: now,
        item: {
          type: "CommandExecution",
          id: item.id,
          process_id: item.processId,
          command: item.argv,
          cwd: pathToFileURL(item.cwd).href,
          parsed_cmd: [{ type: "unknown", cmd: command }],
          source: item.userShell ? "user_shell" : "unified_exec_startup",
          status: item.status,
          aggregated_output: item.aggregated_output,
          exit_code: item.exit_code,
          duration: {
            secs: Math.floor(duration / 1000),
            nanos: (duration % 1000) * 1e6,
          },
        },
      });
    }
    if (other.length)
      data += this.event({ type: "visible_activity", items: other });
    return data;
  }
  response(item: InputItem, context: boolean, display?: InputItem) {
    const turn = this.#turn;
    const visible =
      turn && !context
        ? completed(display ?? item, this.thread, turn, this.#at ?? Date.now())
        : undefined;
    const input = visible && item.role === "user";
    if (item.role === "assistant" || item.type.endsWith("_call"))
      this.#sampled = this.#sequence;
    const metadata = {
      history_sequence: this.#sequence + 1,
      sampled_through_sequence: this.#sampled,
      client_authored: false,
      user_input_order: input ? this.#order : undefined,
    };
    const before = visible && !input ? this.event(visible) : "";
    const data = this.entry("response_item", item, metadata);
    return before + data + (visible && input ? this.event(visible) : "");
  }
}
