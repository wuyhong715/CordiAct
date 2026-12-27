// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/model_request.rs
// and core/src/session/turn.rs::try_run_sampling_request (Apache-2.0).
import { setTimeout as wait } from "node:timers/promises";
import type { Turn } from "../turn.ts";
import {
  addUsage,
  errorText,
  isCall,
  type StreamEvent,
  type Complete,
  type InputItem,
  type Dict,
} from "../types.ts";
import { normalize } from "./history.ts";

export function modelRequest(
  turn: Turn,
  input: InputItem[],
  compact = false,
): Dict {
  const { model, settings: c, options, history } = turn;
  const tools = compact ? [] : turn.router.specs();
  const reasoning: Dict = {
    effort: options.effort ?? c.effort ?? model.default_reasoning_level,
  };
  if (
    c.reasoning_summary &&
    c.reasoning_summary !== "none" &&
    model.supports_reasoning_summary_parameter
  )
    reasoning.summary = c.reasoning_summary;
  if (turn.code) reasoning.context = "all_turns";
  const text: Dict = {};
  if (model.support_verbosity)
    text.verbosity = c.verbosity ?? model.default_verbosity;
  if (!compact && options.schema)
    text.format = {
      type: "json_schema",
      name: "codex_output_schema",
      strict: true,
      schema: options.schema,
    };
  const preamble =
    turn.code && tools.length
      ? [
          {
            type: "additional_tools",
            id: turn.toolsId,
            role: "developer",
            tools,
          },
        ]
      : [];
  const context = turn.context;
  return {
    model: options.model,
    stream: true,
    input: [...preamble, ...context, ...normalize(input)],
    ...(turn.code ? {} : { tools }),
    tool_choice: "auto",
    parallel_tool_calls: !turn.code && model.supports_parallel_tool_calls,
    reasoning,
    store: false,
    include: ["reasoning.encrypted_content"],
    prompt_cache_key: history.id,
    ...(options.serviceTier ? { service_tier: options.serviceTier } : {}),
    ...(Object.keys(text).length ? { text } : {}),
    client_metadata: {
      thread_id: history.id,
      originator: "cordiact",
      session_id: history.id,
      "x-codex-installation-id": turn.state.installation,
      root_turn_id: turn.id,
      turn_id: turn.id,
      "x-codex-window-id": history.id + ":0",
      "x-codex-turn-metadata": JSON.stringify({
        installation_id: turn.state.installation,
        thread_id: history.id,
        turn_id: turn.id,
      }),
    },
  };
}
export interface Sample {
  items: InputItem[];
  complete: Complete;
}
export async function sample(
  turn: Turn,
  input: InputItem[],
  compact = false,
): Promise<Sample> {
  const body = modelRequest(turn, input, compact);
  for (let attempt = 0; ; attempt++) {
    turn.signal.throwIfAborted();
    const items: InputItem[] = [];
    let streamed = false;
    try {
      const complete = await turn.system.call<Complete, StreamEvent>(
        "responses/stream",
        body,
        turn.signal,
        (event) => {
          switch (event.type) {
            case "delta":
              if (!compact && event.text) {
                streamed = true;
                turn.ui.delta(event.text);
              }
              break;
            case "item":
              items.push(event.item);
              break;
          }
        },
      );
      if (!complete?.id) throw Error("missing response completion");
      const seen = new Set(
        turn.history.items.filter(isCall).map((i) => i.call_id),
      );
      for (const item of items) {
        if (isCall(item)) {
          if (item.status && item.status !== "completed")
            throw Error("incomplete tool call");
          if (
            typeof item.call_id !== "string" ||
            !item.call_id ||
            seen.has(item.call_id)
          )
            throw Error("missing or duplicate call_id");
          if (typeof item.name !== "string" || !item.name)
            throw Error("missing tool name");
          seen.add(item.call_id);
        }
      }
      addUsage(turn.usage, complete.usage);
      turn.lastTokens =
        (complete.usage?.input_tokens ?? 0) +
        (complete.usage?.output_tokens ?? 0);
      return { items, complete };
    } catch (err) {
      turn.signal.throwIfAborted();
      // Never replay visible text or a partially delivered tool call.
      if (
        streamed ||
        items.length ||
        attempt >= turn.settings.stream_retries ||
        errorText(err) !== "Responses stream disconnected"
      )
        throw err;
      turn.ui.notice(
        `连接中断，正在重试 ${attempt + 1}/${turn.settings.stream_retries}`,
      );
      await wait(Math.min(10000, 200 * 2 ** attempt), undefined, {
        signal: turn.signal,
      });
    }
  }
}
