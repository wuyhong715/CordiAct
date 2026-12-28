// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/session/turn.rs,
// core/src/stream_events_utils.rs and core/src/compact.rs (Apache-2.0).
import {
  beginHooks,
  stopHook,
  interruptHook,
  compactHook,
} from "../hooks/runtime.ts";
import { publish } from "./receipts.ts";
import { turnPreferences } from "./preferences.ts";
import { agentContext } from "./agent-policy.ts";
import { proposalParts } from "./proposal.ts";
import { prompt } from "../assets.ts";
import type { Turn } from "../turn.ts";
import {
  errorText,
  isCall,
  record,
  summaryParts,
  textOf,
  type InputItem,
  type Content,
} from "../types.ts";
import { accountGoal } from "../tools/control.ts";
import { closeSessions } from "../tools/agents.ts";
import { processLifecycle } from "../tools/background.ts";
import { Router } from "../tools/router.ts";
import { message, projectPath, text } from "./context.ts";
import { interrupted, normalize } from "./history.ts";

function display(turn: Turn, item: InputItem) {
  if (item.type === "message" && item.role === "assistant") {
    const raw = textOf(item);
    const { visible: value, plan } =
      turn.options.planMode && turn.ui.plan
        ? proposalParts(raw)
        : { visible: raw, plan: undefined };
    if (plan || value) turn.last = plan || value;
    if (!value || (turn.options.planMode && !value.trim())) return;
    turn.item(
      "item.completed",
      {
        id: turn.next(),
        type: "agent_message",
        text: value,
        ...(item.phase ? { phase: item.phase } : {}),
      },
      item.id,
    );
  } else if (item.type === "reasoning" && Array.isArray(item.summary)) {
    const parts = summaryParts(item);
    const summary = parts.join("\n");
    if (summary)
      turn.item(
        "item.completed",
        {
          id: turn.next(),
          type: "reasoning",
          text: summary,
        },
        item.id,
        { summaryParts: parts, summaryStreamed: !!turn.ui.summary },
      );
  } else if (item.type === "web_search_call") {
    const action = record(item.action) ? item.action : { type: "other" };
    const web = {
      id: turn.next(),
      type: "web_search",
      call_id: item.id,
      query: action.query ?? "",
      action,
    };
    turn.item("item.started", web);
    turn.item("item.completed", web);
  }
}
function estimate(items: InputItem[]) {
  return Math.ceil(Buffer.byteLength(JSON.stringify(items)) / 4);
}
function threshold(turn: Turn) {
  return (
    turn.settings.model_auto_compact_token_limit ??
    turn.model.auto_compact_token_limit ??
    Math.floor(
      (turn.settings.model_context_window ?? turn.model.context_window) * 0.9,
    )
  );
}

export async function compact(
  turn: Turn,
  keepCurrent = false,
  trigger: "auto" | "manual" = "manual",
) {
  const { history, settings } = turn;
  if (!history.items.length) return;
  turn.ui.notice("正在压缩会话上下文…");
  const prefix = prompt("compact/summary_prefix");
  const source = history.items.slice();
  const tail = keepCurrent ? source.splice(-turn.currentInputs) : [];
  if (!source.length) return;
  await compactHook(turn, true, trigger);
  const original = source.slice();
  const instruction = message(
    "user",
    text(settings.compact_prompt || prompt("compact/prompt")),
  );
  const sample = turn.state.plugins.capabilities.getOr("llm", () =>
    turn.state.plugins.get("sample"),
  );
  let summary = "";
  for (;;) {
    try {
      const answer = await sample(turn, [...source, instruction], true);
      if (answer.items.some(isCall))
        throw Error("compaction attempted to use a tool");
      summary = answer.items
        .filter((i) => i.type === "message" && i.role === "assistant")
        .map(textOf)
        .join("\n")
        .trim();
      break;
    } catch (e) {
      if (errorText(e) !== "context window exceeded" || source.length <= 1)
        throw e;
      source.splice(0, Math.max(1, Math.floor(source.length / 4)));
    }
  }
  if (!summary) throw Error("empty compaction summary");
  const recent = new Set<InputItem>();
  let room = Math.min(20000, Math.floor(threshold(turn) / 4));
  for (const item of source.toReversed()) {
    if (
      item.type !== "message" ||
      item.role !== "user" ||
      history.isContext(item) ||
      history.retained(item) ||
      textOf(item).startsWith(prefix)
    )
      continue;
    const size = estimate([item]);
    if (size > room) break;
    recent.add(item);
    room -= size;
  }
  const keep = original.filter((i) => history.retained(i) || recent.has(i));
  await history.compact(summary, prefix, tail, keep);
  await compactHook(turn, false, trigger, summary);
  turn.lastTokens = 0;
}

export async function prepare(turn: Turn) {
  const context = turn.state.plugins.capabilities.getOr("systemPrompt", () =>
    turn.state.plugins.get("context"),
  );
  turn.context = await context(turn.settings, turn.options, turn.model);
  const tools = turn.state.plugins.capabilities.getOr(
    "tools",
    () => (current: Turn) => turn.state.plugins.definitions(current),
  );
  turn.router = new Router(turn, await tools(turn));
  const namespaces = [
    ...new Set(turn.router.deferred().map((def) => def.namespace!)),
  ].sort();
  const parts = turn.context.findLast((i) => i.role === "developer")?.content;
  if (turn.state.path === "/root" && !turn.options.reviewerFor)
    for (const part of turn.state.memory?.instructions ?? [])
      parts?.push(text(part));
  if (namespaces.length)
    parts?.push(
      text(
        [
          "<tools>",
          "Deferred tool namespaces:",
          ...namespaces.map(
            (ns) => "- " + ns + ": " + turn.router.describe(ns),
          ),
          "</tools>",
        ].join("\n"),
      ),
    );
  // Role and mode are independent developer messages before the environment.
  const roles = agentContext(turn);
  if (roles.length) {
    const firstUser = turn.context.findIndex((i) => i.role === "user");
    turn.context.splice(
      firstUser < 0 ? turn.context.length : firstUser,
      0,
      ...roles,
    );
  }
}
export async function runTurn(turn: Turn, input: Content[]) {
  const { history, options } = turn;
  turn.emit({ type: "turn.started" });
  let started = false;
  try {
    const hookInputs = await beginHooks(turn, input);
    await prepare(turn);
    const priorMail = turn.state.group.drain(history.id);
    history.markContext(priorMail);
    history.items.push(...priorMail);
    const injections =
      !turn.initial &&
      !turn.options.isolated &&
      !turn.options.codeReviewFor &&
      !turn.options.reviewerFor &&
      !turn.options.memoryFor &&
      turn.state.path === "/root"
        ? (
            await turn.state.plugins.get("skills")(
              turn.settings,
              input,
              turn.explicitSkills,
              async () =>
                turn.settings.trusted && !turn.options.noEnvironment
                  ? projectPath(turn.settings.root)
                  : [],
            )
          ).map((v) => message("user", text(v)))
        : [];
    injections.unshift(...hookInputs);
    turn.currentInputs = 1 + injections.length;
    await history.start(
      turn.initial ?? message("user", ...input),
      turn.id,
      undefined,
      injections,
      turn.options.planMode,
      turnPreferences(turn.settings, turn.options),
    );
    started = true;
    turn.auxiliary?.start();
    let compacted = false;
    let empty = 0;
    for (let step = 0; ; step++) {
      turn.signal.throwIfAborted();
      if (options.maxSteps !== undefined && step >= options.maxSteps)
        throw Error("turn reached --max-steps");
      if (
        !compacted &&
        history.items.length > 1 &&
        Math.max(turn.lastTokens, estimate(history.items)) >= threshold(turn)
      ) {
        await compact(turn, step === 0, "auto");
        compacted = true;
      }
      turn.steps++;
      const sample = turn.state.plugins.capabilities.getOr("llm", () =>
        turn.state.plugins.get("sample"),
      );
      let batch;
      try {
        batch = await sample(turn, history.items);
      } catch (err) {
        if (
          errorText(err) !== "context window exceeded" ||
          compacted ||
          history.items.length < 2
        )
          throw err;
        await compact(turn, step === 0, "auto");
        compacted = true;
        batch = await sample(turn, history.items);
      }
      turn.signal.throwIfAborted();
      const { items, complete } = batch;
      const calls = items.filter(isCall);
      const priorGoal = history.goal?.status;
      accountGoal(turn, complete.usage);
      // Persist the completed sampling result before doing any work. A crash
      // after dispatch cannot re-execute an unpaired call during resume.
      if (
        turn.settings.memories?.disable_on_external_context &&
        items.some((i) => i.type === "web_search_call")
      )
        history.excludeMemory();
      history.items.push(...items);
      await history.flush();
      for (const item of items) display(turn, item);
      if (calls.length) {
        const outputs = await turn.router.dispatch(calls);
        history.items.push(...outputs);
        if (turn.reviewBlock) throw Error(turn.reviewBlock);
      }
      const changed = turn.goalChanges.splice(0);
      history.items.push(...changed);
      if (priorGoal === "active" || changed.length) await history.saveGoal();
      else if (calls.length) await history.flush();
      const commands = await turn.auxiliary?.drain();
      const mail = turn.state.group.drain(history.id);
      if (commands) mail.push(...commands);
      history.markContext(mail);
      for (const input of turn.ui.drain?.() ?? [])
        mail.push(message("user", ...input));
      if (mail.length) {
        history.items.push(...mail);
        await history.flush();
      }
      if (
        !calls.length &&
        complete.end_turn !== false &&
        !mail.length &&
        !changed.length
      ) {
        if (await stopHook(turn)) continue;
        if (turn.auxiliary) turn.auxiliary.accepting = false;
        turn.signal.throwIfAborted();
        if (!turn.last && items.length === 0)
          throw Error("empty Responses result");
        break;
      }
      empty = items.length ? 0 : empty + 1;
      if (empty > 2)
        throw Error("provider returned repeated empty continuations");
      if (estimate(history.items) < threshold(turn)) compacted = false;
    }
    if (turn.planId)
      turn.item("item.completed", {
        id: turn.planId,
        type: "todo_list",
        items: turn.planItems,
      });
    await history.complete(turn.id, turn.last, turn.usage);
    publish(turn);
    if (turn.diff?.latest) turn.ui.diff?.(turn.diff.latest);
    turn.emit({ type: "turn.completed", usage: turn.usage });
    return turn.last;
  } catch (e) {
    const reason = turn.signal.aborted ? interrupted : errorText(e);
    const commands = await turn.auxiliary?.close();
    if (started) {
      if (commands?.length) {
        history.markContext(commands);
        history.items.push(...commands);
      }
      history.items = normalize(history.items);
      await history
        .flush({ type: "turn_aborted", turn_id: turn.id, reason })
        .then(() => {
          if (!turn.signal.aborted || turn.last) publish(turn, true);
        })
        .catch(() => {});
    }
    if (turn.signal.aborted) {
      await interruptHook(turn).catch(() => {});
      await closeSessions(turn.state);
    }
    turn.emit({ type: "error", message: reason });
    turn.emit({ type: "turn.failed", error: { message: reason } });
    throw e;
  } finally {
    try {
      await turn.router?.close();
    } finally {
      // Long-lived PTYs cannot extend a turn-scoped grant to a later turn.
      for (const session_id of turn.scopedProcesses) {
        const task = turn.state.processes.get(session_id);
        if (!task) continue;
        turn.state.processes.delete(session_id);
        await turn.system.call("process/close", { session_id }).catch(() => {});
        processLifecycle(turn.state).transition(task, "cleaned", session_id);
      }
    }
  }
}
