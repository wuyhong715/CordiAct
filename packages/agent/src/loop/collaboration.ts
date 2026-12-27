// Port of Codex rust-v0.180.0 prompts/src/update_plan_instructions.rs,
// models-manager/src/collaboration_mode_presets.rs (Apache-2.0).
import { assets, type Model } from "../assets.ts";
import type { Settings, SessionOptions } from "../types.ts";

export const collaborationModes = [
  { name: "Plan", mode: "plan", model: null, reasoning_effort: "medium" },
  { name: "Default", mode: "default", model: null, reasoning_effort: null },
] satisfies import("@codex-v2/CollaborationModeMask").CollaborationModeMask[];

export function checklistEnabled(settings: Settings) {
  return settings.update_plan ?? settings.features?.plan_tool ?? false;
}

// Only apply this to release-owned text. In particular do not rewrite
// custom instructions or an AGENTS.md file that discusses the plan tool.
export function withoutChecklist(source: string) {
  const lines = source.split(/(?<=\n)/);
  const result: string[] = [];
  for (let i = 0; i < lines.length;) {
    const line = lines[i]!.trimEnd();
    if (
      [
        "## Planning",
        "## `update_plan`",
        "## Plan tool",
        "## Plan Mode vs update_plan tool",
      ].includes(line)
    ) {
      let end = i + 1;
      while (end < lines.length && !/^#{1,2} /.test(lines[end]!)) end++;
      if (
        line !== "## Planning" ||
        lines
          .slice(i, end)
          .some(
            (v) =>
              v.startsWith("You have access to an `update_plan` tool") ||
              v.startsWith(
                "When `update_plan` is available, follow this section",
              ),
          )
      ) {
        i = end;
        continue;
      }
    }
    if (
      line === "Progress visibility:" &&
      lines[i + 1]?.startsWith("If update_plan is available")
    ) {
      i += 2;
      if (lines[i]?.trim() === "") i++;
      continue;
    }
    if (
      line.startsWith("- Use the plan tool ") ||
      line.startsWith("- If you create a checklist or task list,")
    ) {
      i++;
      while (i < lines.length && /^[ \t]/.test(lines[i]!)) i++;
      continue;
    }
    result.push(lines[i++]!);
  }
  return result.join("");
}

export function baseInstructions(
  c: Settings,
  options: SessionOptions,
  model: Model,
) {
  if (options.baseInstructions) return options.baseInstructions;
  const value =
    model.model_messages.instructions_template ?? assets.prompts.default!;
  return checklistEnabled(c) ? value : withoutChecklist(value);
}

export function collaboration(
  c: Settings,
  options: SessionOptions,
  model: Model,
) {
  if (
    options.planMode == null ||
    options.codeReviewFor ||
    options.memoryFor ||
    options.reviewerFor
  )
    return;
  const name = options.planMode ? "plan" : "default";
  const bundled =
    model.model_messages.collaboration_modes?.[name] ??
    assets.prompts["collaboration/" + name]!;
  const value =
    options.collaborationInstructions ??
    (checklistEnabled(c) ? bundled : withoutChecklist(bundled));
  if (value) return "<collaboration_mode>" + value + "</collaboration_mode>";
}
