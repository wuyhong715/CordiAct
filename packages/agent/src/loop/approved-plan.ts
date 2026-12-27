// Port of Codex rust-v0.180.0 core/src/session/approved_plan.rs (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { modelInfo, prompt } from "../assets.ts";
import type { SessionState } from "../turn.ts";
import type { InputItem } from "../types.ts";

export class InvalidPlan extends Error {}

function fallback(state: SessionState, markdown: string) {
  const { settings, options } = state;
  const model = modelInfo(options.model, settings);
  const limit = settings.model_context_window ?? model.context_window;
  const bytes = 4 * Math.min(10000, Math.floor((limit * 0.95) / 4));
  const policy = model.truncation_policy;
  const size = Math.min(
    bytes,
    policy.limit * (policy.mode === "bytes" ? 1 : 4),
  );
  const raw = Buffer.from(markdown);
  const items: InputItem[] = [];
  const tooLarge = () =>
    new InvalidPlan(
      "The executor could not read the plan attachment and the complete plan is too large to send as context. Implement it in the original thread.",
    );
  if (raw.length > bytes || size <= 0) throw tooLarge();
  for (let start = 0; start < raw.length;) {
    let end = Math.min(raw.length, start + size);
    while (end > start && end < raw.length && (raw[end]! & 0xc0) === 0x80)
      end--;
    if (end === start || items.length === 32) throw tooLarge();
    items.push({
      type: "function_call_output",
      id: "fco_" + randomUUIDv7(),
      namespace: "agent",
      name: "proposed_plan",
      output: raw.toString("utf8", start, end),
    });
    start = end;
  }
  return items;
}

export async function approvedPlan(
  state: SessionState,
  markdown: string,
  path?: string,
) {
  const { options, grants, history, system } = state;
  if (!markdown.trim()) throw new InvalidPlan("The approved plan is empty.");
  if (
    path &&
    !options.isolated &&
    !options.noEnvironment &&
    !/\p{Cc}/u.test(path)
  ) {
    const matches = await system
      .call<boolean>(
        "files/matchText",
        { path, text: markdown, grants },
        AbortSignal.timeout(5000),
      )
      .catch(() => false);
    if (matches === true)
      return {
        prompt: "Read the approved plan at " + path + " and implement it.",
      };
  }
  const items = fallback(state, markdown);
  await history.inject(items.map((item) => ({ item, retention: "default" })));
  return { prompt: prompt("collaboration/implement") };
}
