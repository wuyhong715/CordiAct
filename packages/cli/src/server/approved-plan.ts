// Port of Codex rust-v0.180.0 core/src/session/approved_plan.rs
// and app-server/src/request_processors/turn_processor.rs (Apache-2.0).
import { isAbsolute } from "node:path";
import { randomUUIDv7 } from "node:crypto";
import {
  modelInfo,
  string,
  type Agent,
  type Dict,
  type InputItem,
} from "@cordiact/agent";
import { RpcError, validateInputText } from "./connection.ts";

function fallback(agent: Agent, markdown: string) {
  const { settings, options } = agent.state;
  const model = modelInfo(options.model);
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
    new RpcError(
      -32600,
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

export async function prepareApprovedPlan(agent: Agent, p: Dict) {
  const { options, grants, history, system } = agent.state;
  const markdown = string(p.markdown, "markdown");
  validateInputText([markdown]);
  const path = p.attachmentPath == null ? undefined : string(p.attachmentPath);
  if (path !== undefined && !isAbsolute(path))
    throw new RpcError(
      -32602,
      "`attachmentPath` must be absolute on the app server",
    );
  if (!markdown.trim())
    throw new RpcError(-32600, "The approved plan is empty.");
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
  const items = fallback(agent, markdown);
  const at = history.items.length;
  history.items.push(...items);
  try {
    await history.flush();
  } catch (e) {
    history.items.splice(at);
    throw e;
  }
  return { prompt: "Implement the plan." };
}
