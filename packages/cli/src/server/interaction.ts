// Adapted from OpenAI Codex rust-v0.181.0-alpha.32 app-server/src/bespoke_event_handling.rs
// and app-server-protocol/src/protocol/v2 (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import type { GuardianApprovalReviewAction } from "@codex-v2/GuardianApprovalReviewAction";
import type { Thread } from "@codex-v2/Thread";
import type { Turn } from "@codex-v2/Turn";
import type { ThreadItem } from "@codex-v2/ThreadItem";
import type { UserInput } from "@codex-v2/UserInput";
import type { ToolRequestUserInputParams } from "@codex-v2/ToolRequestUserInputParams";
import {
  addUsage,
  interrupted as interruptionMessage,
  zeroUsage,
  record,
  modelInfo,
  text,
  type Agent,
  type Interaction,
  type McpInput,
  type ApprovalRequest,
  type Permissions,
  type ReviewEvent,
  type PermissionRequest,
  type PermissionDecision,
  parsePermissions,
  describePermissions,
  type Dict,
  type ThreadEvent,
} from "@cordiact/agent";
import type { Endpoint } from "./connection.ts";
import {
  assistant,
  describe,
  fromEvent,
  goal,
  turn,
  usage,
} from "./protocol.ts";

function toProfile(value: Permissions) {
  const fs = value.file_system;
  return {
    network: value.network,
    fileSystem: fs ? { read: fs.read ?? null, write: fs.write ?? null } : null,
  };
}
export class ThreadUI implements Interaction {
  readonly rpc: Endpoint;
  readonly originator: string;
  readonly turns: Turn[] = [];
  readonly cumulative = zeroUsage();
  readonly waiting = new Map<
    symbol,
    "waitingOnApproval" | "waitingOnUserInput"
  >();
  readonly #pending = new Map<string, ThreadItem>();
  readonly #messages: string[] = [];
  #startTime = 0;
  #updated?: number;
  #answer?: string;
  readonly #streamIds = new Set<string>();
  #error?: string;
  #goal?: string;
  agent!: Pick<Agent, "id" | "state">;
  #nickname?: string;
  input: UserInput[] = [];
  active?: Turn;
  constructor(rpc: Endpoint, originator: string) {
    this.rpc = rpc;
    this.originator = originator;
  }
  child(state: Agent["state"], nickname: string) {
    const ui = new ThreadUI(this.rpc, this.originator);
    ui.agent = { id: state.history.id, state };
    ui.#nickname = nickname;
    return ui;
  }
  childInput(task: string) {
    this.input = [{ type: "text", text: task, text_elements: [] }];
  }
  agentActivity(item: Extract<ThreadItem, { type: "subAgentActivity" }>) {
    if (this.active) this.#end(item);
  }
  get id() {
    return this.agent.id;
  }
  get status(): Thread["status"] {
    return this.active
      ? { type: "active", activeFlags: [...new Set(this.waiting.values())] }
      : { type: "idle" };
  }
  get ids() {
    return { threadId: this.id, turnId: this.active?.id };
  }
  /** Alpha app-server resume semantics replay every unfinished item so a
   * reconnecting editor can rebuild its live view without guessing state. */
  replayPending() {
    const startedAtMs = Date.now();
    for (const item of this.#pending.values())
      this.rpc.notify("item/started", {
        ...this.ids,
        item: { ...item, startedAtMs, completedAtMs: null },
        startedAtMs,
      });
  }
  describe(include = true) {
    const { history, settings, options } = this.agent.state;
    const thread = describe(
      settings,
      { ...history.meta, model: options.model },
      history.path,
      this.originator,
      include ? (this.active ? [...this.turns, this.active] : this.turns) : [],
      this.status,
      this.#updated,
    );
    if (options.parent) {
      const state = this.agent.state;
      const owned = options.agentVersion === "v2";
      thread.sessionId = state.group.root;
      thread.parentThreadId = options.parent.threadId;
      thread.agentNickname = this.#nickname ?? null;
      thread.reasoningEffort =
        options.effort ??
        settings.effort ??
        modelInfo(options.model, settings).default_reasoning_level ??
        null;
      thread.source = {
        subAgent: {
          thread_spawn: {
            parent_thread_id: thread.parentThreadId,
            depth: state.path.split("/").length - 2,
            agent_path: owned ? state.path : null,
            agent_nickname: thread.agentNickname,
            agent_role: null,
          },
        },
      };
      thread.threadSource = "subagent";
      thread.canAcceptDirectInput = !owned;
      if (owned) thread.preview = "";
    }
    return thread;
  }
  changed() {
    this.rpc.notify("thread/status/changed", {
      threadId: this.id,
      status: this.status,
    });
  }
  notifyGoal() {
    const g = goal(this.agent.state.history.goal);
    if (this.#goal === JSON.stringify(g)) return;
    if (g)
      this.rpc.notify("thread/goal/updated", {
        ...this.ids,
        turnId: this.active?.id ?? null,
        goal: g,
      });
    else if (this.#goal)
      this.rpc.notify("thread/goal/cleared", { threadId: this.id });
    this.#goal = JSON.stringify(g);
  }
  dynamic(
    params: import("@codex-v2/DynamicToolCallParams").DynamicToolCallParams,
    signal: AbortSignal,
  ) {
    return this.rpc.request("item/tool/call", params, signal);
  }
  #start(item: ThreadItem) {
    const startedAtMs = Date.now();
    item = { ...item, startedAtMs, completedAtMs: null };
    this.#pending.set(item.id, item);
    this.rpc.notify("item/started", { ...this.ids, item, startedAtMs });
  }
  #end(item: ThreadItem) {
    if (!this.#pending.has(item.id)) this.#start(item);
    const completedAtMs = Date.now();
    const startedAtMs =
      this.#pending.get(item.id)?.startedAtMs ?? completedAtMs;
    this.#pending.delete(item.id);
    item = { ...item, startedAtMs, completedAtMs };
    if ("durationMs" in item) item.durationMs = completedAtMs - startedAtMs;
    this.active?.items.push(item);
    this.rpc.notify("item/completed", {
      ...this.ids,
      item,
      contentTokenCount: null,
      completedAtMs,
    });
  }
  readState(readState: import("@codex-v2/ThreadReadState").ThreadReadState) {
    this.rpc.notify("thread/readState/changed", {
      threadId: this.id,
      readState,
    });
  }
  hook(
    method: "hook/started" | "hook/completed",
    turnId: string | null,
    run: Dict,
  ) {
    this.rpc.notify(method, { threadId: this.id, turnId, run });
  }
  rateLimits(
    rateLimits: import("@codex-v2/RateLimitSnapshot").RateLimitSnapshot,
  ) {
    this.rpc.notify("account/rateLimits/updated", { rateLimits });
  }
  summary(event: import("@cordiact/agent").SummaryEvent) {
    if (!this.active) return;
    const id = event.id;
    if (event.type === "complete") {
      this.#end({ id, type: "reasoning", summary: event.parts, content: [] });
      return;
    }
    if (!this.#pending.has(id))
      this.#start({ id, type: "reasoning", summary: [], content: [] });
    if (event.type === "start") return;
    const ids = {
      threadId: this.id,
      turnId: this.active.id,
      itemId: id,
      summaryIndex: event.index,
    };
    if (event.type === "part")
      this.rpc.notify(
        "item/reasoning/summaryPartAdded",
        ids satisfies import("@codex-v2/ReasoningSummaryPartAddedNotification").ReasoningSummaryPartAddedNotification,
      );
    else
      this.rpc.notify("item/reasoning/summaryTextDelta", {
        ...ids,
        delta: event.text,
      } satisfies import("@codex-v2/ReasoningSummaryTextDeltaNotification").ReasoningSummaryTextDeltaNotification);
  }
  diff(diff: string) {
    if (!this.active) return;
    this.rpc.notify("turn/diff/updated", {
      threadId: this.id,
      turnId: this.active.id,
      diff,
    } satisfies import("@codex-v2/TurnDiffUpdatedNotification").TurnDiffUpdatedNotification);
  }
  plan(event: import("@cordiact/agent").ProposedPlanEvent) {
    if (!this.active) return;
    const { id } = event;
    if (event.type === "complete") {
      this.#end({ type: "plan", id, text: event.text });
      return;
    }
    if (!this.#pending.has(id)) this.#start({ type: "plan", id, text: "" });
    if (event.type === "delta")
      this.rpc.notify("item/plan/delta", {
        threadId: this.id,
        turnId: this.active.id,
        itemId: id,
        delta: event.text,
      } satisfies import("@codex-v2/PlanDeltaNotification").PlanDeltaNotification);
  }
  delta(value: string, id?: string, phase?: string) {
    this.#answer = id ?? this.#answer ?? randomUUIDv7();
    this.#streamIds.add(this.#answer);
    if (!this.#pending.has(this.#answer))
      this.#start(assistant(this.#answer, "", phase));
    this.rpc.notify("item/agentMessage/delta", {
      ...this.ids,
      itemId: this.#answer,
      delta: value,
    });
  }
  clientUserMessageId?: string;
  #user(content: UserInput[]) {
    this.#end({
      type: "userMessage",
      id: randomUUIDv7(),
      clientId: this.clientUserMessageId ?? null,
      content,
    });
    this.clientUserMessageId = undefined;
  }
  reviewMode(stage: "enter" | "exit", review: string, request?: string) {
    if (request)
      this.input = [{ type: "text", text: request, text_elements: [] }];
    this.#end({
      type: stage === "enter" ? "enteredReviewMode" : "exitedReviewMode",
      id: randomUUIDv7(),
      review,
    });
  }
  steer(value: string) {
    this.#messages.push(value);
  }
  drain() {
    return this.#messages.splice(0).map((value) => {
      this.#user([{ type: "text", text: value, text_elements: [] }]);
      return [text(value)];
    });
  }
  commandDelta(itemId: string, delta: string) {
    if (this.active)
      this.rpc.notify("item/commandExecution/outputDelta", {
        ...this.ids,
        itemId,
        delta,
      });
  }
  notice(value: string) {
    this.rpc.notify("warning", {
      message: value,
      threadId: this.agent?.id ?? null,
      turnId: this.active?.id ?? null,
    });
  }
  event(e: ThreadEvent, info?: Parameters<Interaction["event"]>[1]) {
    if (e.type === "thread.started") return;
    if (e.type === "turn.started") {
      const current = this.active ?? turn(info?.turnId ?? randomUUIDv7());
      if (info?.rootTurnId) current.rootTurnId = info.rootTurnId;
      this.active = current;
      this.#error = undefined;
      this.#startTime = Date.now();
      current.startedAt = Math.floor(this.#startTime / 1000);
      this.changed();
      this.rpc.notify("turn/started", { threadId: this.id, turn: current });
      if (this.input.length) this.#user(this.input.splice(0));
    } else if (e.type === "error") {
      this.#error = e.message;
    } else if (e.type === "turn.completed" || e.type === "turn.failed") {
      if (e.type === "turn.completed" && !info?.details?.userShell) {
        addUsage(this.cumulative, e.usage);
        const { settings, options } = this.agent.state;
        const window =
          settings.model_context_window ??
          modelInfo(options.model, settings).context_window;
        this.rpc.notify("thread/tokenUsage/updated", {
          ...this.ids,
          tokenUsage: {
            total: usage(this.cumulative),
            last: usage(info?.lastUsage),
            modelContextWindow: Math.floor(window * 0.95),
          },
        });
      }
      this.finish(
        e.type === "turn.failed" ? (this.#error ?? e.error.message) : undefined,
      );
    } else if ("item" in e) {
      const item = e.item;
      if (info?.details?.agentActivity) return;
      if (item.type === "reasoning" && info?.details?.summaryStreamed) return;
      if (item.type === "todo_list" && Array.isArray(item.items)) {
        if (e.type === "item.completed") return;
        this.rpc.notify("turn/plan/updated", {
          ...this.ids,
          explanation: info?.details?.explanation ?? null,
          plan:
            info?.details?.plan ??
            item.items.map((step) => ({
              step: step.text,
              status: step.completed ? "completed" : "pending",
            })),
        });
        return;
      }
      const id =
        item.type === "agent_message"
          ? info?.sourceId && this.#streamIds.has(info.sourceId)
            ? info.sourceId
            : (this.#answer ?? info?.sourceId)
          : info?.sourceId;
      const data = fromEvent(
        info?.details?.changes
          ? { ...item, changes: info.details.changes }
          : item,
        id ?? item.id,
        info?.details?.cwd ?? this.agent.state.settings.root,
      );
      if (!data) return;
      if (data.type === "commandExecution" && info?.details?.processId)
        data.processId = info.details.processId;
      if (data.type === "mcpToolCall" && info?.details?.mcp) {
        data.readOnlyHint = info.details.mcp.readOnlyHint ?? null;
        if (data.result)
          data.result._meta = JSON.parse(
            JSON.stringify(info.details.mcp.meta ?? null),
          );
      }
      if (data.type === "reasoning" && info?.details?.summaryParts)
        data.summary = info.details.summaryParts;
      if (e.type === "item.started") this.#start(data);
      if (e.type === "item.completed") {
        this.#end(data);
        if (item.type === "agent_message") {
          this.#streamIds.delete(data.id);
          if (data.id === this.#answer) this.#answer = undefined;
        }
      }
    }
  }
  finish(error?: string, interrupted = false) {
    const t = this.active;
    if (!t) return;
    if (error === interruptionMessage) interrupted = true;
    t.status = interrupted ? "interrupted" : error ? "failed" : "completed";
    if (error && !interrupted)
      t.error = {
        message: error,
        codexErrorInfo: null,
        additionalDetails: null,
        misalignment: null,
      };
    t.completedAt = this.#updated = Math.floor(Date.now() / 1000);
    t.durationMs = this.#startTime ? Date.now() - this.#startTime : 0;
    t.itemsView = "full";
    this.notifyGoal();
    this.turns.push(t);
    this.#pending.clear();
    this.#streamIds.clear();
    this.#messages.length = 0;
    this.waiting.clear();
    this.#answer = undefined;
    this.active = undefined;
    this.#startTime = 0;
    this.changed();
    this.rpc.notify("turn/completed", {
      threadId: this.id,
      turn: {
        ...t,
        itemsView:
          t.items.length === 1 &&
          t.items[0]?.type === "commandExecution" &&
          t.items[0].source === "userShell"
            ? "notLoaded"
            : "summary",
        items: t.items.filter((i) => i.type === "agentMessage").slice(-1),
      },
    });
  }
  async #request(
    method: string,
    params: Dict,
    signal: AbortSignal,
    flag: "waitingOnApproval" | "waitingOnUserInput",
  ) {
    const key = Symbol();
    this.waiting.set(key, flag);
    this.changed();
    try {
      return await this.rpc.request(method, params, signal);
    } finally {
      this.waiting.delete(key);
      this.changed();
    }
  }
  review({ request, review, id, startedAtMs }: ReviewEvent) {
    const cwd = request.cwd ?? this.agent.state.settings.root;
    let action: GuardianApprovalReviewAction;
    if (request.kind === "command")
      action = {
        type: "command",
        source: "unifiedExec",
        command: request.command ?? request.detail,
        cwd,
      };
    else if (request.kind === "patch")
      action = { type: "applyPatch", cwd, files: request.files ?? [] };
    else if (request.kind === "permissions" && request.permissions)
      action = {
        type: "requestPermissions",
        reason: request.explanation ?? null,
        permissions: toProfile(request.permissions),
      };
    else {
      const [server = "", toolName = ""] = request.title.split(" · ");
      action = {
        type: "mcpToolCall",
        server,
        toolName,
        connectorId: null,
        connectorName: null,
        toolTitle: null,
      };
    }
    const base = {
      ...this.ids,
      startedAtMs,
      reviewId: id,
      targetItemId: request.sourceId ?? null,
      review,
      action,
    };
    if (review.status === "inProgress")
      this.rpc.notify("item/autoApprovalReview/started", base);
    else
      this.rpc.notify("item/autoApprovalReview/completed", {
        ...base,
        completedAtMs: Date.now(),
        decisionSource: "agent",
      });
  }
  async permissions(
    req: PermissionRequest,
    signal: AbortSignal,
  ): Promise<PermissionDecision | undefined> {
    const result = await this.#request(
      "item/permissions/requestApproval",
      {
        ...this.ids,
        itemId: req.callId,
        environmentId: "local",
        startedAtMs: Date.now(),
        cwd: req.cwd,
        reason: req.reason ?? null,
        permissions: toProfile(req.permissions),
      },
      signal,
      "waitingOnApproval",
    );
    if (
      result.strictAutoReview === true ||
      !record(result.permissions) ||
      (result.scope !== "turn" && result.scope !== "session")
    )
      return;
    const value = result.permissions;
    return {
      scope: result.scope,
      permissions: parsePermissions(
        { network: value.network, file_system: value.fileSystem },
        req.cwd,
      ),
    };
  }
  async elicit(request: McpInput, signal: AbortSignal) {
    if (
      !this.active ||
      this.id !== request.threadId ||
      this.active.id !== request.turnId
    )
      return;
    return this.#request(
      "mcpServer/elicitation/request",
      request,
      signal,
      "waitingOnApproval",
    );
  }
  async approve(req: ApprovalRequest, signal: AbortSignal) {
    const common = {
      ...this.ids,
      itemId: req.sourceId ?? randomUUIDv7(),
      reason: [
        req.title,
        req.explanation,
        req.permissions
          ? "仅此命令\n" + describePermissions(req.permissions)
          : undefined,
      ]
        .filter(Boolean)
        .join(" · "),
      startedAtMs: Date.now(),
    };
    if (req.kind === "mcp") {
      const res = await this.#request(
        "mcpServer/elicitation/request",
        {
          ...this.ids,
          serverName: req.title.split(" · ")[0],
          environmentId: null,
          mode: "form",
          _meta: null,
          message: req.title + "\n" + req.detail,
          requestedSchema: { type: "object", properties: {} },
        },
        signal,
        "waitingOnApproval",
      );
      return res.action === "accept";
    }
    const patch = req.kind === "patch";
    const res = await this.#request(
      patch
        ? "item/fileChange/requestApproval"
        : "item/commandExecution/requestApproval",
      patch
        ? { ...common, grantRoot: null }
        : {
            ...common,
            kind: "command",
            environmentId: "local",
            command: req.command ?? req.detail,
            cwd: req.cwd ?? this.agent.state.settings.root,
            ...(req.permissions
              ? { additionalPermissions: toProfile(req.permissions) }
              : {}),
            commandActions: [],
            availableDecisions: ["accept", "decline", "cancel"],
          },
      signal,
      "waitingOnApproval",
    );
    return res.decision === "accept" || res.decision === "acceptForSession";
  }
  async ask(
    question: string,
    _options: string[],
    signal: AbortSignal,
    info?: Parameters<Interaction["ask"]>[3],
  ) {
    if (!this.active || !info) return;
    const request: ToolRequestUserInputParams = {
      threadId: this.id,
      turnId: this.active.id,
      itemId: info.callId,
      isBlocking: true,
      autoResolutionMs: null,
      questions: [
        {
          id: info.id,
          header: info.header,
          question,
          options: info.options,
          isOther: true,
          isSecret: false,
        },
      ],
    };
    const result = await this.#request(
      "item/tool/requestUserInput",
      request,
      signal,
      "waitingOnUserInput",
    );
    const response = record(result.answers)
      ? result.answers[info.id]
      : undefined;
    if (
      record(response) &&
      Array.isArray(response.answers) &&
      typeof response.answers[0] === "string"
    )
      return response.answers[0];
    return undefined;
  }
}
