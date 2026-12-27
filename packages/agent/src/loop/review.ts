// OpenAI Codex rust-v0.180.0 prompts/src/review_request.rs,
// core/src/{session,tasks}/review.rs and protocol/src/review_format.rs
// (Apache-2.0). Keep the reviewer's transcript out of the parent conversation.
import { randomUUIDv7 } from "node:crypto";
import type { ReviewTarget } from "@codex-v2/ReviewTarget";
import { assets, modelInfo, prompt, catalogModels } from "../assets.ts";
import { Plugins } from "../plugins.ts";
import { Turn } from "../turn.ts";
import { AgentGroup, closeSessions } from "../tools/agents.ts";
import { codeTools } from "../tools/code.ts";
import { editTools } from "../tools/edit.ts";
import { shellTools, type Execution } from "../tools/shell.ts";
import { controlTools } from "../tools/control.ts";
import {
  errorText,
  object,
  string,
  type Interaction,
  type SessionOptions,
  type Settings,
} from "../types.ts";
import { message, text } from "./context.ts";
import { History, interrupted } from "./history.ts";
import { runTurn } from "./run.ts";

export type { ReviewTarget };

function required(value: unknown, name: string) {
  const result = string(value, name).trim();
  if (!result) throw Error(name + " must not be empty");
  return result;
}

export function reviewTarget(value: unknown): ReviewTarget {
  const raw = object(value);
  switch (raw.type) {
    case "uncommittedChanges":
      return { type: raw.type };
    case "baseBranch": {
      const branch = required(raw.branch, "branch");
      if (/^-|[\0\r\n]/.test(branch)) throw Error("invalid branch");
      return { type: raw.type, branch };
    }
    case "commit":
      return {
        type: raw.type,
        sha: required(raw.sha, "sha"),
        title: raw.title == null ? null : string(raw.title).trim() || null,
      };
    case "custom":
      return {
        type: raw.type,
        instructions: required(raw.instructions, "instructions"),
      };
    default:
      throw Error("unknown review target");
  }
}

export function reviewHint(target: ReviewTarget) {
  switch (target.type) {
    case "uncommittedChanges":
      return "current changes";
    case "baseBranch":
      return "changes against '" + target.branch + "'";
    case "commit":
      return (
        "commit " +
        [...target.sha].slice(0, 7).join("") +
        (target.title ? ": " + target.title : "")
      );
    case "custom":
      return target.instructions;
  }
}

async function git(turn: Turn, ...args: string[]) {
  const result = await turn.system.call<Execution>(
    "process/exec",
    {
      argv: ["/usr/bin/git", "--no-pager", "--no-optional-locks", ...args],
      review_only: true,
      yield_time_ms: 5000,
    },
    turn.signal,
  );
  if (result.session_id != null)
    await turn.system.call("process/close", { session_id: result.session_id });
  return result.exit_code === 0 ? result.output.trim() : "";
}

// Resolve refs as arguments, never as shell source. Prefer the tracking ref
// when it is strictly ahead of the local branch.
async function mergeBase(turn: Turn, branch: string) {
  const valid = (value: string) =>
    /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/.test(value);
  const resolve = (ref: string) =>
    git(turn, "rev-parse", "--verify", "--end-of-options", ref + "^{commit}");
  try {
    let ref = await resolve(branch);
    if (!valid(ref)) return;
    const upstream = await resolve(branch + "@{upstream}");
    if (
      valid(upstream) &&
      (await git(turn, "merge-base", ref, upstream)) === ref
    )
      ref = upstream;
    const base = await git(turn, "merge-base", "HEAD", ref);
    return valid(base) ? base : undefined;
  } catch {
    turn.signal.throwIfAborted();
    return;
  }
}

function render(template: string, values: Record<string, string>) {
  return prompt("review/" + template).replace(
    /\{\{(\w+)\}\}/g,
    (_, name) => values[name]!,
  );
}

async function request(turn: Turn, target: ReviewTarget) {
  switch (target.type) {
    case "uncommittedChanges":
      return prompt("review/UNCOMMITTED_PROMPT");
    case "custom":
      return target.instructions;
    case "commit":
      return render(
        target.title ? "COMMIT_PROMPT_WITH_TITLE" : "COMMIT_PROMPT",
        { sha: target.sha, title: target.title ?? "" },
      );
    case "baseBranch": {
      const base = await mergeBase(turn, target.branch);
      return base
        ? render("BASE_BRANCH_PROMPT", {
            base_branch: target.branch,
            merge_base_sha: base,
          })
        : render("BASE_BRANCH_PROMPT_BACKUP", { branch: target.branch });
    }
  }
}

function number(value: unknown) {
  if (typeof value !== "number" || !Number.isFinite(value))
    throw Error("invalid review score");
  return value;
}

function line(value: unknown) {
  const n = number(value);
  if (!Number.isInteger(n) || n < 0 || n > 0xffffffff)
    throw Error("invalid line number");
  return n;
}

export function reviewOutput(raw: string) {
  let explanation = raw.trim();
  let block = "";
  try {
    const start = raw.indexOf("{"),
      end = raw.lastIndexOf("}");
    if (start < 0 || end <= start) throw Error("plain review");
    const data = object(JSON.parse(raw.slice(start, end + 1)));
    string(data.overall_correctness);
    number(data.overall_confidence_score);
    if (!Array.isArray(data.findings)) throw Error("invalid findings");
    const findings = data.findings.map((f: unknown) => {
      const finding = object(f);
      const where = object(finding.code_location);
      const range = object(where.line_range);
      number(finding.confidence_score);
      const priority = number(finding.priority);
      if (
        !Number.isInteger(priority) ||
        priority < -2147483648 ||
        priority > 2147483647
      )
        throw Error("invalid review priority");
      const location =
        string(where.absolute_file_path) +
        ":" +
        line(range.start) +
        "-" +
        line(range.end);
      const body = string(finding.body)
        .replaceAll("\r\n", "\n")
        .replace(/\n$/, "");
      return [
        "- " + string(finding.title) + " — " + location,
        ...(body ? body.split("\n").map((s) => "  " + s) : []),
      ].join("\n");
    });
    explanation = string(data.overall_explanation).trim();
    if (findings.length)
      block = [
        findings.length === 1 ? "Review comment:" : "Full review comments:",
        ...findings,
      ].join("\n\n");
  } catch {
    // Plain text and incomplete objects retain the exact reviewer prose.
  }
  return {
    summary:
      [explanation, block].filter(Boolean).join("\n\n") ||
      "Reviewer failed to output a response.",
    context: render("exit_success", {
      results: explanation + (block ? "\n\n" + block : ""),
    }),
  };
}

async function reviewer(parent: Turn, input: string) {
  const settings: Settings = {
    ...parent.settings,
    approval: "never",
    reviewer: "user",
    memories: null,
    web_search: "disabled",
    features: {
      ...parent.settings.features,
      goals: false,
      multi_agent: false,
      exec_permission_approvals: false,
      request_permissions_tool: false,
      default_mode_request_user_input: false,
    },
  };
  const model = settings.review_model?.trim() || parent.options.model;
  let effort = parent.options.effort ?? settings.effort ?? undefined;
  if (
    model !== parent.options.model &&
    effort &&
    catalogModels(settings).some((m) => m.slug === model)
  ) {
    const levels = modelInfo(model, settings).supported_reasoning_levels;
    if (!levels.some((l) => l.effort === effort))
      effort =
        levels[Math.floor((levels.length - 1) / 2)]?.effort ??
        modelInfo(model, settings).default_reasoning_level;
  }
  const options: SessionOptions = {
    ...parent.options,
    model,
    effort,
    schema: undefined,
    search: "disabled",
    planMode: false,
    subagents: false,
    ephemeral: true,
    interactive: false,
    baseInstructions: assets.prompts["review/rubric"],
    codeReviewFor: { threadId: parent.history.id, turnId: parent.id },
  };
  const history = await History.create(parent.system, settings, model, true);
  const plugins = new Plugins();
  plugins.provide("context", parent.state.plugins.get("context"));
  plugins.provide("sample", parent.state.plugins.get("sample"));
  plugins.tools("review-shell", shellTools);
  plugins.tools("review-edit", editTools);
  plugins.tools("review-control", controlTools);
  plugins.tools("review-code", codeTools);
  const ids = new Map<string, string>();
  let sequence = 0;
  const interaction: Interaction = {
    delta() {},
    notice: (value) => parent.ui.notice(value),
    approve: async () => false,
    ask: async () => undefined,
    event(event, info) {
      if (!("item" in event) || event.item.type === "agent_message") return;
      const item = event.item;
      if (!ids.has(item.id)) ids.set(item.id, parent.next());
      parent.item(
        event.type,
        { ...item, id: ids.get(item.id)! },
        info?.sourceId,
        info?.details,
      );
    },
  };
  const child = new Turn(
    {
      ...parent.state,
      settings,
      options,
      history,
      interaction,
      plugins,
      memory: undefined,
      group: new AgentGroup(parent.state.group.root),
      processes: new Map(),
      storage: new Map(),
      grants: [],
      nextItem: () => "review_" + sequence++,
      rootTurnId: parent.id,
    },
    parent.signal,
  );
  try {
    return await runTurn(child, [text(input)]);
  } finally {
    await closeSessions(child.state);
    await child.state.group.close();
    await history.close();
    await plugins.close();
  }
}

export async function reviewTask(turn: Turn, target: ReviewTarget) {
  const label = reviewHint(target);
  const input = await request(turn, target);
  turn.ui.reviewMode?.("enter", label, input);
  turn.emit({ type: "turn.started" });
  let recorded = false;
  let exited = false;
  try {
    const result = reviewOutput(await reviewer(turn, input));
    turn.signal.throwIfAborted();
    await turn.history.start(
      message("user", text(result.context)),
      turn.id,
      label,
    );
    recorded = true;
    const id = "msg_" + randomUUIDv7();
    turn.history.items.push({
      type: "message",
      id,
      role: "assistant",
      content: [{ type: "output_text", text: result.summary }],
    });
    await turn.history.complete(turn.id, result.summary, turn.usage);
    exited = true;
    turn.ui.reviewMode?.("exit", result.summary);
    turn.item(
      "item.completed",
      { type: "agent_message", id: turn.next(), text: result.summary },
      id,
    );
    turn.emit({ type: "turn.completed", usage: turn.usage });
    return result.summary;
  } catch (error) {
    const reason = turn.signal.aborted ? interrupted : errorText(error);
    if (!recorded && turn.signal.aborted) {
      await turn.history.start(
        message("user", text(prompt("review/exit_interrupted"))),
        turn.id,
        label,
      );
      recorded = true;
    }
    if (recorded && !exited)
      await turn.history
        .flush({ type: "turn_aborted", turn_id: turn.id, reason })
        .catch(() => {});
    if (!exited)
      turn.ui.reviewMode?.(
        "exit",
        turn.signal.aborted
          ? "Review was interrupted. Please re-run /review and wait for it to complete."
          : reason,
      );
    turn.emit({ type: "error", message: reason });
    turn.emit({ type: "turn.failed", error: { message: reason } });
    throw error;
  }
}
