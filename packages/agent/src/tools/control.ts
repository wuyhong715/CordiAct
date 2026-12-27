// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/ext/goal/src/{accounting,tool}.rs
// and core/src/tools/handlers/request_user_input.rs (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { assets, prompt } from "../assets.ts";
import type { Turn } from "../turn.ts";
import type { History } from "../loop/history.ts";
import { message, text } from "../loop/context.ts";
import {
  integer,
  object,
  string,
  type Dict,
  type Goal,
  type Usage,
  type InputItem,
} from "../types.ts";
import type { Definition } from "./router.ts";

const report =
  "Goal achieved. Report final usage from this tool result's structured goal fields. If `goal.tokenBudget` is present, include token usage from `goal.tokensUsed` and `goal.tokenBudget`. If `goal.timeUsedSeconds` is greater than 0, summarize elapsed time in a concise, human-friendly form appropriate to the response language.";
const now = () => Math.floor(Date.now() / 1000);
const remaining = (g?: Goal) =>
  g?.tokenBudget == null ? null : Math.max(0, g.tokenBudget - g.tokensUsed);
const objective = (goal: Goal): InputItem => ({
  type: "function_call_output",
  id: "fco_" + randomUUIDv7(),
  name: "goal_objective",
  namespace: "agent",
  output: goal.objective,
});
function instructions(goal: Goal, mode: "continuation" | "budget_limit") {
  const body = prompt("goals/" + mode)
    .replaceAll("{{ time_used_seconds }}", String(goal.timeUsedSeconds))
    .replaceAll("{{ tokens_used }}", String(goal.tokensUsed))
    .replaceAll("{{ token_budget }}", String(goal.tokenBudget ?? "none"))
    .replaceAll(
      "{{ remaining_tokens }}",
      String(remaining(goal) ?? "unlimited"),
    )
    .replaceAll("{{ objective }}", () => goal.objective);
  return (
    '<codex_internal_context source="goal">\n' +
    body +
    "\n</codex_internal_context>"
  );
}
export function continuation(goal: Goal) {
  return instructions(goal, "continuation");
}

export function newGoal(
  id: string,
  objective: string,
  tokenBudget: number | null,
): Goal {
  objective = objective.trim();
  if (!objective || Array.from(objective).length > 4000)
    throw Error("goal objective must contain between 1 and 4000 characters");
  return {
    threadId: id,
    objective,
    status: "active",
    tokenBudget,
    tokensUsed: 0,
    timeUsedSeconds: 0,
    createdAt: now(),
    updatedAt: now(),
  };
}
export async function userGoal(
  history: History,
  value: string,
  budget?: number | null,
) {
  const g = history.goal;
  if (budget === undefined && value === "clear") {
    history.goal = undefined;
  } else if (
    budget === undefined &&
    (value === "pause" || value === "resume")
  ) {
    if (!g) throw Error("没有可用目标");
    if (value === "resume" && remaining(g) === 0) throw Error("目标预算已耗尽");
    g.status = value === "resume" ? "active" : "paused";
    g.updatedAt = now();
  } else {
    const goal = newGoal(history.id, value, budget ?? null);
    history.goal = goal;
    if (!history.meta.title) history.meta.title = goal.objective.slice(0, 100);
    history.items.push(objective(goal));
  }
  await history.saveGoal();
}

export function accountGoal(turn: Turn, usage?: Partial<Usage> | null) {
  const goal = turn.history.goal;
  if (
    !goal ||
    goal.status !== "active" ||
    turn.settings.features?.goals === false
  )
    return;
  goal.tokensUsed +=
    Math.max(
      0,
      (usage?.input_tokens ?? 0) - (usage?.cached_input_tokens ?? 0),
    ) + (usage?.output_tokens ?? 0);
  const elapsed = Math.floor((performance.now() - turn.goalTimestamp) / 1000);
  goal.timeUsedSeconds += elapsed;
  turn.goalTimestamp += elapsed * 1000;
  goal.updatedAt = now();
  if (remaining(goal) === 0) {
    goal.status = "budget_limited";
    turn.goalChanges.push(
      message("user", text(instructions(goal, "budget_limit"))),
    );
  }
}

async function runGoal(turn: Turn, name: string, args: Dict) {
  const h = turn.history;
  if (name === "create_goal") {
    if (h.goal && h.goal.status !== "complete")
      throw Error(
        "cannot create a new goal because this thread has an unfinished goal; complete the existing goal first",
      );
    const budget =
      args.token_budget == null ? null : integer(args.token_budget, 0, 1);
    h.goal = newGoal(h.id, string(args.objective, "objective"), budget);
    turn.goalTimestamp = performance.now();
    turn.goalChanges.push(objective(h.goal));
    await h.saveGoal();
  } else if (name === "update_goal") {
    if (!h.goal)
      throw Error("cannot update goal because this thread has no goal");
    const status = args.status;
    if (status !== "complete" && status !== "blocked" && status !== "paused")
      throw Error(
        "update_goal can only mark the existing goal complete, blocked, or paused at the user's explicit request; resume, budget-limited, and usage-limited status changes are controlled by the user or system",
      );
    if (status === "complete" || h.goal.status !== "budget_limited") {
      h.goal.status = status;
      h.goal.updatedAt = now();
      if (status === "complete") turn.goalChanges.length = 0;
    }
    await h.saveGoal();
  }
  const g = h.goal;
  const completion =
    name === "update_goal" &&
    g?.status === "complete" &&
    (g.tokenBudget != null || g.timeUsedSeconds > 0);
  return {
    goal: g ?? null,
    remainingTokens: remaining(g),
    completionBudgetReport: completion ? report : null,
  };
}

async function ask(
  turn: Turn,
  request: Dict,
  signal: AbortSignal,
  callId: string,
) {
  if (
    !turn.options.planMode &&
    !turn.settings.features?.default_mode_request_user_input
  )
    throw Error("request_user_input is unavailable in Default mode");
  const input = request.questions;
  if (!Array.isArray(input) || input.length < 1 || input.length > 3)
    throw Error("expected one to three questions");
  const answers: Dict = Object.create(null);
  for (const body of input) {
    const q = object(body);
    const id = string(q.id);
    if (!id || Object.hasOwn(answers, id))
      throw Error("missing or duplicate question id");
    const title = string(q.question);
    if (
      !Array.isArray(q.options) ||
      q.options.length < 2 ||
      q.options.length > 3
    )
      throw Error("expected two or three options");
    const options = q.options.map((option) => {
      const item = object(option);
      return {
        label: string(item.label),
        description: string(item.description),
      };
    });
    const rows = options.map((o) => o.label + "  " + o.description);
    const reply = await turn.ui.ask(title, rows, signal, {
      id,
      header: string(q.header),
      options,
      callId,
    });
    if (!reply?.trim())
      throw Error(
        "request_user_input was cancelled before receiving a response",
      );
    const index = rows.indexOf(reply);
    answers[id] = { answers: [options[index]?.label ?? reply] };
  }
  return { answers };
}

export function controlTools(turn: Turn): Definition[] {
  const tools: Definition[] = [];
  for (const ns of assets.auxiliary.deferred) {
    if (ns.name !== "goals" && ns.name !== "message_user") continue;
    if (ns.name === "message_user" && turn.settings.user_input === false)
      continue;
    if (
      ns.name === "goals" &&
      (turn.inspecting ||
        turn.settings.features?.goals === false ||
        turn.state.path !== "/root")
    )
      continue;
    for (const original of ns.tools!) {
      const spec = structuredClone(original);
      if (
        ns.name === "message_user" &&
        turn.settings.features?.default_mode_request_user_input
      )
        spec.description = spec.description?.replace(
          " This tool is only available in Plan mode.",
          "",
        );
      tools.push({
        spec,
        deferred: true,
        namespace: ns.name,
        run: async (raw, inv) => {
          turn.item("item.completed", {
            type: "tool_call",
            id: turn.next(),
            tool: ns.name! + spec.name!,
          });
          const args = object(raw);
          const value =
            ns.name === "goals"
              ? await runGoal(turn, spec.name!, args)
              : await ask(turn, args, inv.signal, inv.callId);
          return { output: JSON.stringify(value), value };
        },
      });
    }
  }
  return tools;
}
