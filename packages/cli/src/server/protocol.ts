// Adapted from OpenAI Codex rust-v0.180.0 app-server-protocol and
// app-server/src/codex_message_processor (Apache-2.0). The upstream
// generated TypeScript is used as a build-time contract only.
import type { CollabAgentState } from "@codex-v2/CollabAgentState";
import type { CollabAgentTool } from "@codex-v2/CollabAgentTool";
import type { Thread } from "@codex-v2/Thread";
import type { Turn } from "@codex-v2/Turn";
import type { ThreadGoal } from "@codex-v2/ThreadGoal";
import type { Model } from "@codex-v2/Model";
import type { ThreadStartResponse } from "@codex-v2/ThreadStartResponse";
import type { ThreadItem } from "@codex-v2/ThreadItem";
import { resolve as resolvePath } from "node:path";
import {
  assets,
  catalogModels,
  catalogDefault,
  integer,
  record,
  string,
  interrupted,
  proposalParts,
  timeline,
  textOf,
  type SavedTurn,
  type Agent,
  type Dict,
  type Goal,
  type Settings,
  type Usage,
} from "@cordiact/agent";

export function page<T>(data: T[], args: Dict) {
  const token = args.cursor == null ? "0" : string(args.cursor, "cursor");
  if (!/^\d+$/.test(token)) throw Error("invalid cursor");
  const i = integer(Number(token), 0);
  const limit = integer(args.limit, 100, 1, 1000);
  return {
    data: data.slice(i, i + limit),
    nextCursor: i + limit < data.length ? String(i + limit) : null,
  };
}
// Anchor history pages to item identities. New turns inserted ahead of a
// descending page must not duplicate or drop the next page of older messages.
function historyPage<T>(data: T[], p: Dict, id: (r: T) => string) {
  const token = (v: T) => "at:" + Buffer.from(id(v)).toString("base64url");
  const cursor = p.cursor == null ? "0" : string(p.cursor, "cursor");
  const offset =
    cursor === "0" ? 0 : data.findIndex((row) => token(row) === cursor);
  if (offset < 0) throw Error("unknown history cursor");
  const limit = integer(p.limit, 100, 1, 1000);
  const rows = data.slice(offset, offset + limit);
  const next = data[offset + limit];
  return {
    data: rows,
    nextCursor: next ? token(next) : null,
    backwardsCursor: rows.length ? token(rows[0]!) : null,
  };
}

export function turnPage(turns: Turn[], p: Dict) {
  const view = string(p.itemsView ?? "summary");
  if (!["summary", "notLoaded", "full"].includes(view))
    throw Error("unknown itemsView");
  const ordered = p.sortDirection === "asc" ? turns : turns.toReversed();
  const page = historyPage(ordered, p, (t) => t.id);
  return {
    ...page,
    itemsRevision: null,
    data: page.data.map((t) => ({
      ...t,
      items: view === "notLoaded" ? [] : t.items,
      itemsView: view,
    })),
  };
}

export function itemPage(turns: Turn[], p: Dict) {
  const id = p.turnId == null ? null : string(p.turnId, "turnId");
  const visible = id === null ? turns : turns.filter((t) => t.id === id);
  if (id !== null && !visible.length) throw Error("turn not found: " + id);
  const data = visible.flatMap((t) =>
    t.items.map(
      (item) =>
        ({
          turnId: t.id,
          item,
          startedAtMs: null,
          completedAtMs: null,
        }) satisfies import("@codex-v2/ThreadItemEntry").ThreadItemEntry,
    ),
  );
  if (p.sortDirection === "desc") data.reverse();
  if (record(p.cursor)) {
    if (p.cursor.type !== "item" || !id)
      throw Error("an item cursor requires a turnId");
    const key = string(p.cursor.itemId);
    const at = data.findIndex((i) => i.item.id === key);
    if (at < 0) throw Error("unknown item anchor");
    const next = data[at + 1];
    if (!next) return { data: [], nextCursor: null, backwardsCursor: null };
    p = {
      ...p,
      cursor:
        "at:" +
        Buffer.from(next.turnId + "\0" + next.item.id).toString("base64url"),
    };
  }
  return historyPage(data, p, (i) => i.turnId + "\0" + i.item.id);
}

export function models(args: Dict, c?: Settings) {
  const primary = catalogDefault(c);
  return page(
    catalogModels(c)
      .filter((m) => m.visibility === "list" || args.includeHidden === true)
      .map((m): Model => ({
        id: m.slug,
        model: m.slug,
        upgrade: m.upgrade?.model ?? null,
        upgradeInfo: m.upgrade
          ? {
              model: m.upgrade.model,
              upgradeCopy: null,
              modelLink: null,
              migrationMarkdown: m.upgrade.migration_markdown ?? null,
              retirementAt: m.upgrade.retirement_at ?? null,
            }
          : null,
        availabilityNux: m.availability_nux ?? null,
        displayName: m.display_name,
        description: m.description,
        modelSpecialty: m.model_specialty ?? null,
        hidden: m.visibility !== "list",
        supportedReasoningEfforts: m.supported_reasoning_levels.map((e) => ({
          reasoningEffort: e.effort,
          description: e.description,
        })),
        defaultReasoningEffort: m.default_reasoning_level,
        inputModalities: m.input_modalities,
        supportsPersonality: false,
        multiAgentVersion: m.multi_agent_version ?? null,
        additionalSpeedTiers: m.additional_speed_tiers ?? [],
        serviceTiers: m.service_tiers ?? [],
        defaultServiceTier: m.default_service_tier ?? null,
        availableAccessPrograms: m.available_access_programs ?? null,
        isDefault: m.slug === primary,
      })),
    args,
  );
}
export function goal(g?: Goal): ThreadGoal | null {
  if (!g) return null;
  return {
    ...g,
    status:
      g.status === "budget_limited"
        ? "budgetLimited"
        : g.status === "usage_limited"
          ? "usageLimited"
          : g.status,
  };
}
export function usage(value?: Partial<Usage>) {
  const inputTokens = value?.input_tokens ?? 0,
    outputTokens = value?.output_tokens ?? 0;
  return {
    inputTokens,
    outputTokens,
    totalTokens: inputTokens + outputTokens,
    cachedInputTokens: value?.cached_input_tokens ?? 0,
    cacheWriteInputTokens: value?.cache_write_input_tokens ?? 0,
    reasoningOutputTokens: value?.reasoning_output_tokens ?? 0,
  };
}
export function turn(id: string, clientTurnId: string | null = null): Turn {
  return {
    id,
    clientTurnId,
    rootTurnId: id,
    items: [],
    itemsView: "notLoaded",
    status: "inProgress",
    error: null,
    startedAt: null,
    completedAt: null,
    durationMs: null,
  };
}

export function describe(
  c: Settings,
  meta: Agent["state"]["history"]["meta"],
  path: string | undefined,
  originator: string | null,
  turns: Turn[],
  status: Thread["status"],
  updatedAt?: number,
) {
  const timestamp = Math.floor(Date.parse(meta.timestamp) / 1000);
  const environment = {
    environmentId: "local",
    cwd: meta.cwd,
    runtimeWorkspaceRoots:
      status.type !== "notLoaded"
        ? (c.permissions?.workspace_roots ?? [meta.cwd])
        : [meta.cwd],
  };
  const data: Thread = {
    id: meta.id,
    sessionId: meta.id,
    forkedFromId: meta.forked_from_id ?? null,
    parentThreadId: null,
    preview: meta.title ?? "",
    ephemeral: path == null,
    section: null,
    sectionEnteredAt: null,
    projectId: null,
    historyMode: "paginated",
    modelProvider: meta.model_provider || c.provider,
    model: meta.model || c.model,
    reasoningEffort: meta.conversation?.effort ?? c.effort,
    createdAt: timestamp,
    updatedAt: updatedAt ?? meta.updatedAt ?? timestamp,
    recencyAt: updatedAt ?? meta.updatedAt ?? timestamp,
    status,
    path: path ?? null,
    cwd: meta.cwd,
    cliVersion: assets.version,
    originator: originator ?? meta.client ?? "cordiact",
    source: meta.source ?? "cli",
    threadSource: meta.thread_source ?? null,
    agentNickname: null,
    agentRole: null,
    gitInfo: null,
    name: meta.name ?? null,
    turns,
  };
  return {
    ...data,
    attachedToThreadId: null,
    environments: meta.no_environment ? [] : [environment],
    extra: null,
    canAcceptDirectInput: true,
    daybreakEnabled: null,
    daybreakProgramPropagationEnrolled: false,
  };
}
export function started(agent: Pick<Agent, "state">, thread: Thread) {
  const { options, settings: c } = agent.state;
  const common: ThreadStartResponse = {
    thread,
    model: options.model,
    modelProvider: c.provider,
    serviceTier: options.serviceTier ?? null,
    disabledPluginIds: c.disabledPluginIds ?? [],
    cwd: c.root,
    instructionSources: [],
    approvalPolicy: c.approval === "on-failure" ? "on-request" : c.approval,
    approvalsReviewer: c.reviewer ?? "user",
    reasoningEffort: options.effort ?? c.effort,
    sandbox:
      c.sandbox === "read-only"
        ? {
            type: "readOnly",
            networkAccess: c.permissions?.network_access ?? false,
          }
        : c.sandbox === "workspace-write"
          ? {
              type: "workspaceWrite",
              writableRoots: c.permissions?.additional_writable_roots ?? [],
              networkAccess: c.permissions?.network_access ?? false,
              excludeTmpdirEnvVar:
                c.permissions?.exclude_tmpdir_env_var ?? false,
              excludeSlashTmp: c.permissions?.exclude_slash_tmp ?? false,
            }
          : { type: "dangerFullAccess" },
  };
  return {
    ...common,
    runtimeWorkspaceRoots: c.permissions?.workspace_roots ?? [c.root],
    activePermissionProfile: c.permissions?.active ?? null,
    multiAgentMode: options.subagents ? "explicitRequestOnly" : "disabled",
  };
}
export function assistant(
  id: string,
  text: string,
  phase?: unknown,
): ThreadItem {
  return {
    type: "agentMessage",
    id,
    text,
    phase: phase === "final_answer" || phase === "commentary" ? phase : null,
    moderation: null,
    memoryCitation: null,
    delivery: null,
    questions: null,
    fileEnvironment: null,
  };
}
// CLI and app-server use the same session store. Preserve the richer
// editor view when available and reconstruct messages from raw CLI turns.
export function replay(saved: SavedTurn): Turn {
  if (saved.view) return saved.view as unknown as Turn;
  const { id, start, end, error } = saved;
  const t: Turn = {
    ...turn(id),
    status:
      error === interrupted ? "interrupted" : error ? "failed" : "completed",
    startedAt: start == null ? null : Math.floor(start / 1000),
    completedAt: end == null ? null : Math.floor(end / 1000),
    durationMs: end && start ? Math.max(0, end - start) : null,
    itemsView: "full",
  };
  if (t.status === "failed" && error)
    t.error = {
      message: error,
      codexErrorInfo: null,
      additionalDetails: null,
      misalignment: null,
    };
  for (const { message: item, activity } of timeline(saved)) {
    if (activity) {
      const entry = fromEvent(
        activity,
        activity.id,
        typeof activity.cwd === "string" ? activity.cwd : "",
      );
      if (
        entry?.type === "commandExecution" &&
        typeof activity.processId === "string"
      )
        entry.processId = activity.processId;
      if (entry?.type === "reasoning" && Array.isArray(activity.summary))
        entry.summary = activity.summary;
      if (entry) t.items.push(entry);
      continue;
    }
    if (!item) continue;
    const key = item.id ?? id + "-" + t.items.length;
    if (item.role === "user") {
      const content: import("@codex-v2/UserInput").UserInput[] = [];
      for (const part of item.content ?? []) {
        if (part.type === "input_text")
          content.push({ type: "text", text: part.text, text_elements: [] });
        if (part.type === "input_image")
          content.push(
            "file_id" in part
              ? { type: "image", fileId: part.file_id }
              : { type: "image", url: part.image_url },
          );
        if (part.type === "input_audio")
          content.push(
            "file_id" in part
              ? { type: "audio", fileId: part.file_id }
              : { type: "audio", url: part.audio_url },
          );
      }
      t.items.push({ type: "userMessage", id: key, clientId: null, content });
    } else if (item.role === "assistant") {
      const raw = textOf(item);
      if (!saved.planMode) t.items.push(assistant(key, raw, item.phase));
      else {
        const { visible, plan } = proposalParts(raw);
        if (plan !== undefined)
          t.items.push({ type: "plan", id: key + "-plan", text: plan });
        if (visible.trim()) t.items.push(assistant(key, visible, item.phase));
      }
    }
  }
  return t;
}
export function fromEvent(
  item: Dict,
  id: string,
  cwd: string,
): ThreadItem | undefined {
  const status =
    item.status === "completed"
      ? "completed"
      : item.status === "failed"
        ? "failed"
        : "inProgress";
  const commandStatus = item.status === "declined" ? "declined" : status;
  switch (item.type) {
    case "agent_message":
      return assistant(id, string(item.text), item.phase);
    case "reasoning":
      return {
        id,
        type: "reasoning",
        summary: [string(item.text)],
        content: [],
      };
    case "command_execution": {
      const command = string(item.command);
      return {
        id,
        type: "commandExecution",
        pluginId: null,
        scriptPath: null,
        command,
        cwd,
        processId: null,
        source: item.userShell ? "userShell" : "unifiedExecStartup",
        status: commandStatus,
        commandActions: [
          {
            type: "unknown",
            command:
              typeof item.userShell === "string" ? item.userShell : command,
          },
        ],
        aggregatedOutput:
          commandStatus === "inProgress"
            ? null
            : String(item.aggregated_output ?? ""),
        exitCode: typeof item.exit_code === "number" ? item.exit_code : null,
        durationMs:
          typeof item.durationMs === "number" ? item.durationMs : null,
      };
    }
    case "file_change":
      return {
        id,
        type: "fileChange",
        status,
        changes: (Array.isArray(item.changes) ? item.changes : []).map(
          (change) => {
            const path = string(change.path);
            const absolute = path.startsWith("/")
              ? path
              : resolvePath(cwd, path);
            const move =
              typeof change.move_path === "string" ? change.move_path : null;
            return {
              path,
              pathUri: `env://local${absolute}`,
              kind:
                change.kind === "add"
                  ? { type: "add" }
                  : change.kind === "delete"
                    ? { type: "delete" }
                    : {
                        type: "update",
                        move_path: move,
                        movePathUri: move
                          ? `env://local${move.startsWith("/") ? move : resolvePath(cwd, move)}`
                          : null,
                      },
              diff: change.diff ?? "",
            };
          },
        ),
      };
    case "collab_tool_call": {
      const tools: Record<string, CollabAgentTool> = {
        spawn_agent: "spawnAgent",
        send_input: "sendInput",
        resume_agent: "resumeAgent",
        wait: "wait",
        close_agent: "closeAgent",
        send_message: "sendMessage",
        followup_task: "followupTask",
        interrupt_agent: "interruptAgent",
        list_agents: "listAgents",
      };
      const tool = tools[string(item.tool)];
      if (!tool) return;
      const agentsStates: Record<string, CollabAgentState> = {};
      for (const [key, state] of Object.entries(
        record(item.agents_states) ? item.agents_states : {},
      )) {
        if (!record(state)) continue;
        const value = state.status;
        agentsStates[key] = {
          status:
            value === "pending_init"
              ? "pendingInit"
              : value === "running" ||
                  value === "interrupted" ||
                  value === "completed" ||
                  value === "errored" ||
                  value === "shutdown"
                ? value
                : "notFound",
          message: typeof state.message === "string" ? state.message : null,
        };
      }
      return {
        id,
        type: "collabAgentToolCall",
        tool,
        status,
        agentsStates,
        senderThreadId: string(item.sender_thread_id),
        receiverThreadIds: Array.isArray(item.receiver_thread_ids)
          ? item.receiver_thread_ids
          : [],
        prompt: typeof item.prompt === "string" ? item.prompt : null,
        model: null,
        reasoningEffort: null,
      };
    }
    case "dynamic_tool_call": {
      const success = typeof item.success === "boolean" ? item.success : null;
      return {
        type: "dynamicToolCall",
        id,
        namespace: typeof item.namespace === "string" ? item.namespace : null,
        tool: string(item.tool),
        arguments:
          item.arguments as import("@codex-protocol/serde_json/JsonValue").JsonValue,
        status:
          success == null ? "inProgress" : success ? "completed" : "failed",
        contentItems: Array.isArray(item.contentItems)
          ? item.contentItems
          : null,
        success,
        durationMs: null,
      };
    }
    case "mcp_tool_call": {
      const result = record(item.result) ? item.result : null;
      return {
        id,
        type: "mcpToolCall",
        server: string(item.server),
        tool: string(item.tool),
        status,
        environmentId: null,
        appContext: null,
        mcpAppUi: null,
        pluginId: null,
        readOnlyHint: null,
        arguments: JSON.parse(JSON.stringify(item.arguments ?? {})),
        result: result
          ? {
              content: JSON.parse(JSON.stringify(result.content ?? [])),
              structuredContent: JSON.parse(
                JSON.stringify(result.structured_content ?? null),
              ),
              _meta: null,
            }
          : null,
        error: record(item.error)
          ? { message: string(item.error.message) }
          : null,
        durationMs: null,
      };
    }
    case "web_search":
      return {
        id,
        type: "webSearch",
        query: String(item.query ?? ""),
        action: null,
        results: null,
      };
  }
}
