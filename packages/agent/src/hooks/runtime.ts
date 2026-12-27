// Port of OpenAI Codex rust-v0.180.0 hooks/src/{events,engine/dispatcher}
// and core/src/hook_runtime.rs (Apache-2.0). Hook trust is separate from
// project trust and from sandbox permissions. Recheck tool edits at dispatch.
import type { HookOutputEntry } from "@codex-v2/HookOutputEntry";
import type { HookRunStatus } from "@codex-v2/HookRunStatus";
import { randomUUID } from "node:crypto";
import { spilled } from "./spill.ts";
import {
  discover,
  bundleHash,
  snake,
  type Event,
  type Handler,
} from "./discovery.ts";
import type { SessionState, Turn } from "../turn.ts";
import { message, text } from "../loop/context.ts";
import {
  effectiveMcp,
  errorText,
  record,
  type Dict,
  type ApprovalRequest,
  type Content,
} from "../types.ts";
import { mcpAllowed } from "../tools/mcp-catalog.ts";
import type { Definition, Invocation, Outcome } from "../tools/router.ts";

interface Effect {
  context: string[];
  stop?: string;
  block?: string;
  updated?: Dict;
  decision?: "allow" | "deny";
}
interface TaskResult {
  exitCode: number;
  stdout: string;
  stderr: string;
}
const nonempty = (input: unknown) =>
  typeof input === "string" && input.trim() ? input.trim() : undefined;
function result(
  event: Event,
  task: TaskResult,
  effect: Effect,
  entries: HookOutputEntry[],
): HookRunStatus {
  const reason = nonempty(task.stderr);
  if (task.exitCode === 2 && reason) {
    entries.push({ kind: "feedback", text: reason });
    effect.block = reason;
    return "blocked";
  }
  if (task.exitCode !== 0)
    throw Error(reason ?? "Hook exited with code " + task.exitCode);
  const body = task.stdout.trim();
  if (!body) return "completed";
  const data: unknown = body.startsWith("{") ? JSON.parse(body) : undefined;
  if (record(data)) {
    const warning = nonempty(data.systemMessage);
    if (warning) entries.push({ kind: "warning", text: warning });
    if (data.continue === false) {
      effect.stop = nonempty(data.stopReason) ?? "Hook stopped execution";
      entries.push({ kind: "stop", text: effect.stop });
      return "stopped";
    }
    const extra = record(data.hookSpecificOutput)
      ? data.hookSpecificOutput
      : {};
    if (extra.hookEventName != null && extra.hookEventName !== event)
      throw Error("Unexpected hookEventName");
    if (data.decision === "block" || extra.permissionDecision === "deny") {
      const why = nonempty(extra.permissionDecisionReason ?? data.reason);
      if (!why) throw Error("blocking hook output requires a reason");
      effect.block = why;
      entries.push({ kind: "feedback", text: why });
      return "blocked";
    }
    if (event === "PermissionRequest" && record(extra.decision)) {
      const d = extra.decision;
      if (d.behavior === "deny" || d.behavior === "allow") {
        if (effect.decision !== "deny") effect.decision = d.behavior;
        if (d.behavior === "deny") {
          entries.push({
            kind: "feedback",
            text: nonempty(d.message) ?? "Denied by PermissionRequest hook",
          });
          return "blocked";
        }
      }
    }
    if (event === "PreToolUse" && record(extra.updatedInput)) {
      if (extra.permissionDecision !== "allow")
        throw Error(
          "PreToolUse hook returned updatedInput without permissionDecision:allow",
        );
      effect.updated = extra.updatedInput;
    }
    const context = nonempty(extra.additionalContext);
    if (
      context &&
      [
        "SessionStart",
        "UserPromptSubmit",
        "PreToolUse",
        "PostToolUse",
        "SubagentStart",
      ].includes(event)
    ) {
      effect.context.push(context);
      entries.push({ kind: "context", text: context });
    }
  } else if (
    event === "SessionStart" ||
    event === "UserPromptSubmit" ||
    event === "SubagentStart"
  ) {
    effect.context.push(body);
    entries.push({ kind: "context", text: body });
  }
  return "completed";
}
async function execute(
  state: SessionState,
  h: Handler,
  input: Dict,
  signal: AbortSignal,
): Promise<TaskResult> {
  const { meta } = h;
  if (
    h.pkg &&
    meta.currentHash.split("/")[1] !== (await bundleHash(h.pkg.root, signal))
  )
    throw Error("plugin contents have changed since approval");
  if (meta.handlerType === "mcpTool") {
    const server = effectiveMcp(state.settings).find(
      (m) => m.name === meta.server,
    );
    if (!server || !mcpAllowed(server, meta.tool))
      throw Error("MCP hook tool unavailable");
    const reply = await state.system.call<Dict>(
      "mcp/call",
      {
        server: meta.server,
        tool: meta.tool,
        arguments: {
          ...(record(h.config.input) ? h.config.input : {}),
          hook_input: input,
        },
        interactive: false,
      },
      signal,
    );
    if (reply.isError) throw Error("MCP hook failed");
    const items = Array.isArray(reply.content) ? reply.content : [];
    const stdout = record(reply.structuredContent)
      ? JSON.stringify(reply.structuredContent)
      : items
          .filter((i) => i.type === "text" && typeof i.text === "string")
          .map((i) => i.text)
          .join("\n");
    return { exitCode: 0, stdout, stderr: "" };
  }
  if (meta.handlerType !== "command") throw Error("unsupported hook type");
  const output = { stdout: [] as Buffer[], stderr: [] as Buffer[] };
  const cancel = new AbortController();
  let length = 0;
  const reply = await state.system.call<
    { exitCode: number },
    { type: "stdout" | "stderr"; data: string }
  >(
    "hook/execute",
    { input, command: meta.command, plugin: h.pkg?.root },
    AbortSignal.any([signal, cancel.signal]),
    (ev) => {
      if (ev.type !== "stdout" && ev.type !== "stderr") return;
      const chunk = Buffer.from(ev.data, "base64");
      length += chunk.length;
      if (length > 1024 * 1024) cancel.abort();
      else output[ev.type].push(chunk);
    },
  );
  return {
    ...reply,
    stdout: Buffer.concat(output.stdout).toString(),
    stderr: Buffer.concat(output.stderr).toString(),
  };
}
function payload(
  state: SessionState,
  turn: Turn | undefined,
  handler: Handler,
  extra: Dict,
) {
  const { settings, options, history } = state;
  const event = handler.event;
  const data: Dict = {
    session_id: history.id,
    transcript_path: history.path ?? null,
    cwd: settings.root,
    hook_event_name: event,
    ...extra,
  };
  if (event !== "SessionEnd") {
    data.model = options.model;
    if (event !== "SessionStart") data.turn_id = turn?.id;
    if (event === "PreModelRequest" || event === "PostModelRequest")
      data.thread_id = history.id;
    else
      data.permission_mode =
        settings.approval === "never" ? "bypassPermissions" : "default";
  }
  if (
    handler.config.includeWorkspaceRoots &&
    ["PreToolUse", "PostToolUse", "Stop", "SubagentStop"].includes(event)
  )
    data.workspace_roots = settings.permissions?.workspace_roots ?? [
      settings.root,
    ];
  return data;
}
async function invoke(
  state: SessionState,
  turn: Turn | undefined,
  h: Handler,
  input: Dict,
  effect: Effect,
  signal: AbortSignal,
) {
  const m = h.meta;
  const background = m.handlerType === "command" && m.async;
  const start = Date.now();
  const entries: HookOutputEntry[] = [];
  const run = {
    id:
      snake(h.event).replaceAll("_", "-") +
      ":" +
      m.displayOrder +
      ":" +
      m.sourcePath,
    eventName: m.eventName,
    handlerType: m.handlerType,
    executionMode: background ? "async" : "sync",
    scope:
      h.event === "SessionStart" || h.event === "SessionEnd"
        ? "thread"
        : "turn",
    sourcePath: m.sourcePath,
    source: m.source,
    displayOrder: m.displayOrder,
    statusMessage: m.statusMessage,
    startedAt: Math.floor(start / 1000),
  };
  const notify = state.interaction.hook?.bind(state.interaction);
  const turnId = turn?.id ?? null;
  notify?.("hook/started", turnId, {
    ...run,
    status: "running",
    completedAt: null,
    durationMs: null,
    entries: [],
  });
  let status: HookRunStatus = "failed";
  const timeout = AbortSignal.timeout(
    Math.min(m.timeoutSec * 1000, 2147483647),
  );
  try {
    const out = await execute(
      state,
      h,
      payload(state, turn, h, input),
      AbortSignal.any([signal, timeout]),
    );
    const count = effect.context.length;
    status = result(h.event, out, effect, entries);
    for (let i = count; i < effect.context.length; i++)
      effect.context[i] = await spilled(
        state.history.id,
        effect.context[i]!,
        m.additionalContextLimit ?? 2500,
      );
  } catch (e) {
    const error = timeout.aborted
      ? "Hook timed out"
      : errorText(e).slice(0, 2048);
    entries.push({ kind: "error", text: error });
    if (h.config.onFailure === "block" && !background) effect.block = error;
  } finally {
    const now = Date.now();
    notify?.("hook/completed", turnId, {
      ...run,
      completedAt: Math.floor(now / 1000),
      durationMs: now - start,
      status,
      entries,
    });
    for (const entry of entries)
      if (entry.kind === "warning" || entry.kind === "error")
        state.interaction.notice(entry.text);
  }
}
interface Lifecycle {
  handlers: Handler[];
  started: boolean;
  stopActive: boolean;
  pending: Set<Promise<void>>;
  controller: AbortController;
}
const sessions = new WeakMap<SessionState["history"], Lifecycle>();
function eligible(state: SessionState) {
  const { settings: c, options } = state;
  return (
    c.trusted &&
    c.features?.hooks !== false &&
    !c.ignoreUserConfig &&
    !options.isolated &&
    !options.noEnvironment &&
    !options.side &&
    !options.reviewerFor &&
    !options.codeReviewFor &&
    !options.memoryFor &&
    !options.structured
  );
}
async function matches(
  state: SessionState,
  m: string | null,
  targets: string[],
  signal: AbortSignal,
) {
  if (!m || m === "*") return true;
  if (/^[a-zA-Z0-9_|]+$/.test(m))
    return m.split("|").some((x) => targets.includes(x));
  return state.system
    .call<boolean>("hook/match", { pattern: m, targets }, signal)
    .catch(() => false);
}
async function fire(
  state: SessionState,
  turn: Turn | undefined,
  event: Event,
  extra: Dict,
  targets: string[] = [],
) {
  const effect: Effect = { context: [] };
  const life = sessions.get(state.history);
  if (!life || !eligible(state) || turn?.inspecting) return effect;
  const signal =
    event === "Interrupt" || event === "SessionEnd"
      ? new AbortController().signal
      : turn!.signal;
  for (const hook of life.handlers) {
    if (
      hook.event !== event ||
      (hook.pkg && state.settings.disabledPluginIds?.includes(hook.pkg.id))
    )
      continue;
    const states = state.settings.hookConfig?.state;
    const approval = record(states) ? states[hook.meta.key] : undefined;
    if (record(approval) && approval.enabled === false) continue;
    if (!state.settings.bypassHookTrust) {
      if (!record(approval)) continue;
      const digest = approval.trusted_content_hash
        ? approval.trusted_hash + "/" + approval.trusted_content_hash
        : approval.trusted_hash;
      if (digest !== hook.meta.currentHash) continue;
    }
    signal.throwIfAborted();
    if (!(await matches(state, hook.meta.matcher, targets, signal))) continue;
    if (hook.meta.handlerType === "command" && hook.meta.async) {
      const task = invoke(
        state,
        turn,
        hook,
        extra,
        { context: [] },
        life.controller.signal,
      ).catch(() => {});
      life.pending.add(task);
      void task.then(() => life.pending.delete(task));
    } else await invoke(state, turn, hook, extra, effect, signal);
    if (effect.stop) break;
  }
  return effect;
}
function context(turn: Turn, values: string[]) {
  if (!values.length) return;
  const parts = values.map((s) => message("developer", text(s)));
  turn.history.markContext(parts);
  turn.history.items.push(...parts);
}
function check(effect: Effect) {
  if (effect.stop || effect.block) throw Error(effect.stop ?? effect.block);
}
export async function beginHooks(turn: Turn, input: Content[]) {
  const { settings: c, state, history } = turn;
  if (!eligible(state) || turn.inspecting) return [];
  const discovered = await discover(c, turn.signal);
  const handlers = discovered.handlers.filter(
    (h) =>
      h.meta.enabled && (c.bypassHookTrust || h.meta.trustStatus === "trusted"),
  );
  let life = sessions.get(state.history);
  if (!life) {
    life = {
      handlers,
      started: false,
      stopActive: false,
      pending: new Set(),
      controller: new AbortController(),
    };
    sessions.set(state.history, life);
  }
  life.stopActive = false;
  life.handlers = handlers;
  if (!life.started) {
    life.started = true;
    const source = history.items.length ? "resume" : "startup";
    const role = state.agentRole ?? "default";
    const out =
      state.path === "/root"
        ? await fire(state, turn, "SessionStart", { source }, [source])
        : await fire(
            state,
            turn,
            "SubagentStart",
            { agent_id: history.id, agent_type: role },
            [role],
          );
    check(out);
    context(turn, out.context);
  }
  if (turn.initial || state.path !== "/root" || !input.length) return [];
  const prompt = input
    .flatMap((item) => (item.type === "input_text" ? [item.text] : []))
    .join("");
  const out = await fire(state, turn, "UserPromptSubmit", { prompt });
  check(out);
  return out.context.map((s) => message("developer", text(s)));
}
export async function endHooks(state: SessionState) {
  const life = sessions.get(state.history);
  if (!life) return;
  life.controller.abort();
  await Promise.allSettled(life.pending);
  if (state.path === "/root")
    await fire(state, undefined, "SessionEnd", { reason: "other" }, ["other"]);
  sessions.delete(state.history);
}
export async function stopHook(turn: Turn) {
  const life = sessions.get(turn.history);
  if (!life) return false;
  const details = {
    stop_hook_active: life.stopActive,
    last_assistant_message: turn.last || null,
  };
  const role = turn.state.agentRole ?? "default";
  const out =
    turn.state.path === "/root"
      ? await fire(turn.state, turn, "Stop", details)
      : await fire(
          turn.state,
          turn,
          "SubagentStop",
          {
            ...details,
            agent_id: turn.history.id,
            agent_type: role,
            agent_transcript_path: turn.history.path ?? null,
            transcript_path: turn.state.parentTranscript ?? null,
          },
          [role],
        );
  if (!out.block || out.stop) return false;
  life.stopActive = true;
  context(turn, [out.block]);
  await turn.history.flush();
  return true;
}
export async function interruptHook(turn: Turn) {
  await fire(turn.state, turn, "Interrupt", {});
}
export async function compactHook(
  turn: Turn,
  before: boolean,
  trigger: string,
  summary?: string,
) {
  const out = await fire(
    turn.state,
    turn,
    before ? "PreCompact" : "PostCompact",
    { trigger, compact_summary: summary },
    [trigger],
  );
  if (before) check(out);
}
export async function modelHook(turn: Turn, attempt: number, compact: boolean) {
  if (
    !sessions
      .get(turn.history)
      ?.handlers.some(
        (h) => h.event === "PreModelRequest" || h.event === "PostModelRequest",
      )
  )
    return;
  const params = {
    request_id: randomUUID(),
    kind: compact ? "compaction" : "sampling",
    attempt_number: attempt + 1,
  };
  check(await fire(turn.state, turn, "PreModelRequest", params));
  let completed = false;
  return async (result?: import("../types.ts").Complete, error?: unknown) => {
    if (completed) return;
    completed = true;
    const u = result?.usage;
    await fire(turn.state, turn, "PostModelRequest", {
      ...params,
      status: result ? "completed" : "failed",
      response_id: result?.id ?? null,
      error: error ? errorText(error) : null,
      token_usage: u
        ? { ...u, total_tokens: u.input_tokens + u.output_tokens }
        : null,
    });
  };
}
export async function approvalHook(turn: Turn, r: ApprovalRequest) {
  if (
    !sessions
      .get(turn.history)
      ?.handlers.some((h) => h.event === "PermissionRequest")
  )
    return;
  const name =
    r.kind === "command"
      ? "Bash"
      : r.kind === "patch"
        ? "apply_patch"
        : r.title;
  const out = await fire(
    turn.state,
    turn,
    "PermissionRequest",
    {
      tool_name: name,
      tool_input:
        r.kind === "command" ? { command: r.command } : { input: r.detail },
      tool_use_id: r.sourceId,
    },
    [name],
  );
  if (out.block || out.stop || out.decision === "deny") return false;
  // A hook never authorizes an escape from the sandbox, a user-only request
  // or additional filesystem or network grants.
  if (
    out.decision === "allow" &&
    !r.userOnly &&
    !r.unsandboxed &&
    !r.permissions
  )
    return true;
}
export async function toolHook(
  turn: Turn,
  def: Definition,
  input: unknown,
  inv: Invocation,
): Promise<Outcome> {
  const state = turn.state;
  if (
    !sessions
      .get(state.history)
      ?.handlers.some(
        (h) => h.event === "PreToolUse" || h.event === "PostToolUse",
      )
  )
    return def.run(input, inv);
  const name = def.namespace
    ? def.namespace + "__" + def.spec.name
    : def.spec.name!;
  const shell = name === "exec_command" && record(input) ? input : undefined;
  const tool_name = shell ? "Bash" : name;
  let tool_input: unknown = shell ? { command: shell.cmd } : input;
  const targets = shell ? ["Bash", name] : [name];
  const pre = await fire(
    state,
    turn,
    "PreToolUse",
    { tool_name, tool_input, tool_use_id: inv.callId },
    targets,
  );
  context(turn, pre.context);
  if (pre.block || pre.stop)
    return { failed: true, output: pre.block ?? pre.stop! };
  if (pre.updated) {
    if (shell && typeof pre.updated.command === "string") {
      tool_input = { command: pre.updated.command };
      input = { ...shell, cmd: pre.updated.command };
    } else if (!shell && record(input)) input = tool_input = pre.updated;
  }
  const result = await def.run(input, inv);
  const tool_response =
    shell && record(result.value) ? result.value.output : result.output;
  const post = await fire(
    state,
    turn,
    "PostToolUse",
    { tool_name, tool_input, tool_use_id: inv.callId, tool_response },
    targets,
  );
  context(turn, post.context);
  if (post.block || post.stop)
    return { failed: true, output: post.block ?? post.stop! };
  return result;
}
