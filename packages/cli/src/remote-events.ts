// Port of OpenAI Codex rust-v0.180.0 exec/src/event_processor_with_jsonl_output.rs.
// Raw calls and typed items can describe the same tool. Allocate an exec id
// only when an event becomes visible, including for a tool nested in Code Mode.
import type { ThreadItem } from "@codex-v2/ThreadItem";
import type { Turn } from "@codex-v2/Turn";
import type { TurnPlanStep } from "@codex-v2/TurnPlanStep";
import {
  zeroUsage,
  record,
  string,
  object,
  aborted,
  type Dict,
  type Item,
  type ThreadEvent,
} from "@cordiact/agent";

const snake = (s: string) => s.replace(/[A-Z]/g, (c) => "_" + c.toLowerCase());
function name(namespace: unknown, tool: unknown) {
  return (
    (namespace && namespace !== "functions" ? string(namespace) : "") +
    string(tool)
  );
}
const message = (e: Dict) =>
  string(e.message ?? e.summary) +
  (e.additionalDetails || e.details
    ? " (" + String(e.additionalDetails ?? e.details) + ")"
    : "");
type Details = Dict & { type: string };
function project(i: ThreadItem): Details | undefined {
  switch (i.type) {
    case "agentMessage":
      return {
        type: "agent_message",
        text: string(i.text),
        phase: i.phase ?? undefined,
      };
    case "reasoning": {
      const text = i.summary.join("\n");
      return text.trim() ? { type: "reasoning", text } : undefined;
    }
    case "commandExecution":
      return {
        type: "command_execution",
        command: i.command,
        aggregated_output: i.aggregatedOutput ?? "",
        exit_code: i.exitCode ?? null,
        status: i.status === "declined" ? "failed" : snake(i.status),
      };
    case "fileChange":
      return {
        type: "file_change",
        changes: i.changes.map((c) => ({
          path: c.path,
          path_uri: c.pathUri ?? null,
          kind: c.kind.type,
        })),
        status: snake(i.status),
      };
    case "mcpToolCall":
      return {
        type: "mcp_tool_call",
        server: i.server,
        tool: i.tool,
        arguments: i.arguments,
        result: i.result
          ? {
              content: i.result.content,
              _meta: i.result._meta ?? undefined,
              structured_content: i.result.structuredContent ?? null,
            }
          : null,
        error: i.error ? { message: i.error.message } : null,
        status: snake(i.status),
      };
    case "collabAgentToolCall":
      return {
        type: "collab_tool_call",
        tool: i.tool === "resumeAgent" ? "wait" : snake(i.tool),
        sender_thread_id: i.senderThreadId,
        receiver_thread_ids: i.receiverThreadIds,
        prompt: i.prompt ?? null,
        agents_states: Object.fromEntries(
          Object.entries(i.agentsStates).map(([id, s]) => [
            id,
            { status: snake(s!.status), message: s!.message ?? null },
          ]),
        ),
        status: snake(i.status),
      };
    case "webSearch":
      return {
        type: "web_search",
        call_id: i.id,
        query: i.query,
        action: i.action ?? { type: "other" },
        results: i.results ?? undefined,
      };
    case "imageView":
      return { type: "tool_call", tool: "view_image" };
    case "imageGeneration":
      return { type: "tool_call", tool: "image_generation" };
    case "sleep":
      return { type: "tool_call", tool: "sleep" };
    case "dynamicToolCall":
      return { type: "tool_call", tool: name(i.namespace, i.tool) };
    case "functionCallOutput":
      return { type: "function_call_output", name: name(i.namespace, i.name) };
    case "hookPrompt":
      return { type: "hook_prompt" };
    case "subAgentActivity":
      return i.kind === "started"
        ? undefined
        : { type: "sub_agent_activity", kind: i.kind };
  }
}

export class RemoteTurn {
  #n = 0;
  #open = new Map<string, Item>();
  #pending = new Map<string, { tool: string; id?: string }>();
  #spawned = new Set<string>();
  #usage = zeroUsage();
  #previous = zeroUsage();
  #todo?: Item;
  #last?: string;
  #text?: string;
  #error?: string;
  #started = false;
  #done = false;
  readonly completion = Promise.withResolvers<string>();
  constructor(
    readonly thread: string,
    readonly id: string,
    readonly emit: (e: ThreadEvent) => void,
    private readonly ui?: import("./terminal.ts").Terminal,
  ) {}
  #next() {
    return "item_" + this.#n++;
  }
  #tool(tool: string, id?: string) {
    const item = { id: id ?? this.#next(), type: "tool_call", tool };
    this.emit({ type: "item.completed", item });
  }
  #raw(raw: Dict) {
    const type = string(raw.type),
      call = raw.call_id;
    const key =
      (type.startsWith("custom_")
        ? "custom"
        : type.startsWith("tool_search")
          ? "search"
          : "function") +
      ":" +
      String(call);
    if (
      [
        "custom_tool_call_output",
        "function_call_output",
        "tool_search_output",
      ].includes(type)
    ) {
      const pending = this.#pending.get(key);
      if (pending) {
        this.#pending.delete(key);
        this.#tool(pending.tool, pending.id);
      }
      return;
    }
    if (type === "image_generation_call") return this.#tool("image_generation");
    if (type === "local_shell_call" && raw.status === "completed")
      return this.#tool("local_shell");
    if (
      ![
        "custom_tool_call",
        "function_call",
        "tool_search_call",
        "local_shell_call",
      ].includes(type)
    )
      return;
    const tool =
      type === "tool_search_call"
        ? "tool_search"
        : type === "local_shell_call"
          ? "local_shell"
          : name(raw.namespace, raw.name);
    if (!call && type !== "local_shell_call") return this.#tool(tool);
    const id =
      !call || (type === "custom_tool_call" && tool === "exec")
        ? this.#next()
        : undefined;
    if (id)
      this.emit({
        type: "item.started",
        item: { id, type: "tool_call", tool },
      });
    if (call) this.#pending.set(key, { tool, id });
  }
  #typedId(raw: string) {
    for (const key of ["function:" + raw, "custom:" + raw]) {
      const pending = this.#pending.get(key);
      if (pending && !pending.id) {
        this.#pending.delete(key);
        break;
      }
    }
    return this.#next();
  }
  #spawn(i: ThreadItem) {
    if (
      i.type !== "subAgentActivity" ||
      i.kind !== "started" ||
      this.#spawned.has(i.agentThreadId)
    )
      return;
    this.#spawned.add(i.agentThreadId);
    const item = {
      id: this.#typedId(i.id),
      type: "collab_tool_call",
      tool: "spawn_agent",
      sender_thread_id: this.thread,
      receiver_thread_ids: [i.agentThreadId],
      prompt: null,
      agents_states: {},
    };
    this.emit({
      type: "item.started",
      item: { ...item, status: "in_progress" },
    });
    this.emit({
      type: "item.completed",
      item: { ...item, status: "completed" },
    });
  }
  #item(i: ThreadItem, completed: boolean) {
    this.#spawn(i);
    const text = i.type === "agentMessage" || i.type === "reasoning";
    if (text && !completed) return;
    const details = project(i);
    if (!details) return;
    if (i.type === "agentMessage") {
      this.#last = i.id;
      this.#text = i.text;
    }
    const id = text
      ? this.#next()
      : (this.#open.get(i.id)?.id ?? this.#typedId(i.id));
    const item = { id, ...details };
    if (!completed) this.#open.set(i.id, item);
    else if (!text) this.#open.delete(i.id);
    this.emit({ type: completed ? "item.completed" : "item.started", item });
  }
  #finish(turn: Turn) {
    if (turn.status === "inProgress") return;
    this.#done = true;
    for (const call of this.#pending.values())
      if (!call.id)
        this.emit({
          type: "item.started",
          item: { id: this.#next(), type: "tool_call", tool: call.tool },
        });
    if (this.#todo) this.emit({ type: "item.completed", item: this.#todo });
    for (const item of turn.items) {
      this.#spawn(item);
      if (this.#open.has(item.id)) this.#item(item, true);
    }
    if (turn.status === "interrupted") return this.completion.reject(aborted());
    if (turn.status !== "completed") {
      const error = {
        message: turn.error
          ? message(turn.error)
          : (this.#error ?? "turn failed"),
      };
      this.emit({ type: "turn.failed", error });
      return this.completion.reject(Error(error.message));
    }
    const final = turn.items.findLast((i) => i.type === "agentMessage");
    if (final && final.id !== this.#last) this.#item(final, true);
    const plan = turn.items.findLast((i) => i.type === "plan");
    this.emit({ type: "turn.completed", usage: this.#usage });
    this.completion.resolve(this.#text ?? plan?.text ?? "");
  }
  handle(method: string, p: Dict) {
    if (this.#done || (p.threadId != null && p.threadId !== this.thread))
      return;
    const turn = p.turn as Turn | undefined;
    if ((p.turnId ?? turn?.id ?? this.id) !== this.id) return;
    switch (method) {
      case "item/agentMessage/delta":
        this.ui?.delta(string(p.delta));
        break;
      case "item/commandExecution/outputDelta": {
        const item = this.#open.get(string(p.itemId));
        if (item) this.ui?.commandDelta(item.id, string(p.delta));
        break;
      }
      case "item/plan/delta":
        this.ui?.plan({
          type: "delta",
          id: string(p.itemId),
          text: string(p.delta),
        });
        break;
      case "turn/started":
        if (!this.#started) this.emit({ type: "turn.started" });
        this.#started = true;
        break;
      case "item/started":
      case "item/completed":
        if (this.ui && record(p.item) && p.item.type === "plan") {
          const id = string(p.item.id);
          this.ui.plan(
            method === "item/started"
              ? { type: "start", id }
              : { type: "complete", id, text: string(p.item.text) },
          );
        }
        this.#item(p.item as ThreadItem, method === "item/completed");
        break;
      case "rawResponseItem/completed":
        this.#raw(object(p.item));
        break;
      case "item/mcpToolCall/progress": {
        const i = this.#open.get(string(p.itemId));
        if (
          i?.type === "mcp_tool_call" &&
          string(p.message).trim() &&
          i.progress !== p.message
        ) {
          i.progress = p.message;
          this.emit({ type: "item.updated", item: { ...i } });
        }
        break;
      }
      case "turn/plan/updated": {
        const items = (p.plan as TurnPlanStep[]).map((s) => ({
          text: s.step,
          completed: s.status === "completed",
        }));
        const type = this.#todo ? "item.updated" : "item.started";
        this.#todo = {
          id: this.#todo?.id ?? this.#next(),
          type: "todo_list",
          items,
        };
        this.emit({ type, item: this.#todo });
        break;
      }
      case "thread/tokenUsage/updated": {
        const t = object(object(p.tokenUsage).total);
        for (const [key, value] of Object.entries(t)) {
          const k = snake(key) as keyof ReturnType<typeof zeroUsage>;
          if (
            Object.hasOwn(this.#usage, k) &&
            typeof value === "number" &&
            Number.isSafeInteger(value) &&
            value >= 0
          ) {
            this.#usage[k] += Math.max(0, value - this.#previous[k]);
            this.#previous[k] = value;
          }
        }
        break;
      }
      case "error":
        if (record(p.error)) {
          this.#error = message(p.error);
          this.emit({ type: "error", message: this.#error });
        }
        break;
      case "configWarning":
      case "warning":
      case "deprecationNotice":
        this.emit({
          type: "item.completed",
          item: {
            id: this.#next(),
            type: "error",
            message: message(p),
            severity: "warning",
          },
        });
        break;
      case "turn/completed":
        this.#finish(turn!);
        break;
    }
  }
}
