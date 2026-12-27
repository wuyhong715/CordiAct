// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/model_request.rs
// and core/src/session/turn.rs::try_run_sampling_request (Apache-2.0).
import { modelHook } from "../hooks/runtime.ts";
import { observeLimits } from "./rate-limits.ts";
import { ProposalStream } from "./proposal.ts";
import { assets } from "../assets.ts";
import { randomUUIDv7 } from "node:crypto";
import { setTimeout as wait } from "node:timers/promises";
import type { Turn } from "../turn.ts";
import {
  addUsage,
  summaryParts,
  textOf,
  errorText,
  isCall,
  type StreamEvent,
  type Complete,
  type InputItem,
  type Dict,
} from "../types.ts";
import { text } from "./context.ts";
import { normalize } from "./history.ts";
import { websocketFrame, forgetResponse } from "./continuation.ts";

// core/src/client_common.rs::normalize_image_details. Always transform
// copies, since a later turn may select a different model for this history.
function forProvider(item: InputItem, model: Turn["model"]): InputItem {
  const key =
    item.type === "message"
      ? "content"
      : item.type === "function_call_output" ||
          item.type === "custom_tool_call_output"
        ? "output"
        : undefined;
  const parts = key ? item[key] : undefined;
  if (
    !key ||
    !Array.isArray(parts) ||
    !parts.some((p) => p?.type === "input_image" || p?.type === "input_audio")
  )
    return item;
  return {
    ...item,
    [key]: parts.map((part) => {
      if (
        part?.type === "input_audio" &&
        !model.input_modalities.includes("audio")
      )
        return text(
          "audio content omitted because you do not support audio input",
        );
      if (part?.type !== "input_image") return part;
      if (model.use_responses_lite) {
        const { detail: _, ...rest } = part;
        return rest;
      }
      if (part.detail === "original" && !model.supports_image_detail_original)
        return { ...part, detail: "high" };
      return part;
    }),
  };
}

export function modelRequest(
  turn: Turn,
  input: InputItem[],
  compact = false,
): Dict & { input: Dict[] } {
  const { model, settings: c, options, history } = turn;
  const tools = compact ? [] : turn.router.specs();
  // ModelInfo::service_tier_for_request from protocol/src/openai_models.rs.
  const requested = options.serviceTierForTurn ?? options.serviceTier;
  const tier = requested === "fast" ? "priority" : requested;
  const service =
    tier &&
    tier !== "default" &&
    (tier === "flex" || model.service_tiers?.some((t) => t.id === tier))
      ? tier
      : undefined;
  const reasoning: Dict = {
    effort: options.effort ?? c.effort ?? model.default_reasoning_level,
  };
  const summary = c.reasoning_summary ?? model.default_reasoning_summary;
  if (
    summary &&
    summary !== "none" &&
    model.supports_reasoning_summary_parameter
  )
    reasoning.summary = summary;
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
  if (options.reviewerFor) {
    text.format = assets.guardian.format;
    if (model.support_verbosity) text.verbosity = "low";
  }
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
    input: [...preamble, ...context, ...normalize(input)].map((item) =>
      forProvider(item, model),
    ),
    ...(turn.code ? {} : { tools }),
    tool_choice: "auto",
    parallel_tool_calls: !turn.code && model.supports_parallel_tool_calls,
    reasoning,
    store: false,
    include: ["reasoning.encrypted_content"],
    prompt_cache_key: options.reviewerFor
      ? "guardian:" + options.reviewerFor.threadId
      : turn.state.group.root,
    ...(service ? { service_tier: service } : {}),
    ...(Object.keys(text).length ? { text } : {}),
    client_metadata: {
      ...(options.parent &&
      !options.reviewerFor &&
      !options.codeReviewFor &&
      !options.memoryFor
        ? {
            "x-openai-subagent": "collab_spawn",
            "x-codex-parent-thread-id": options.parent.threadId,
            parent_turn_id: options.parent.turnId,
          }
        : {}),
      ...(options.reviewerFor
        ? {
            "x-openai-subagent": "guardian",
            "x-codex-parent-thread-id": options.reviewerFor.threadId,
            parent_turn_id: options.reviewerFor.turnId,
          }
        : {}),
      ...(options.codeReviewFor
        ? {
            "x-openai-subagent": "review",
            "x-codex-parent-thread-id": options.codeReviewFor.threadId,
            parent_turn_id: options.codeReviewFor.turnId,
          }
        : {}),
      ...(options.memoryFor
        ? { "x-openai-subagent": "memory_" + options.memoryFor }
        : {}),
      thread_id: history.id,
      originator: "cordiact",
      session_id: turn.state.group.root,
      "x-codex-installation-id": turn.state.installation,
      root_turn_id: turn.state.rootTurnId ?? turn.id,
      turn_id: turn.id,
      "x-codex-window-id": history.id + ":0",
      "x-codex-turn-metadata": JSON.stringify({
        installation_id: turn.state.installation,
        session_id: turn.state.group.root,
        thread_id: history.id,
        root_turn_id: turn.state.rootTurnId ?? turn.id,
        window_id: history.id + ":0",
        turn_id: turn.id,
      }),
    },
  };
}
export interface Sample {
  items: InputItem[];
  complete: Complete;
}
// A rejected upgrade has sent no prompt. Cool down once per provider setting,
// and continue the identical request over HTTP without consuming a stream retry.
const websocketCooldown = new WeakMap<object, number>();
export async function sample(
  turn: Turn,
  input: InputItem[],
  compact = false,
): Promise<Sample> {
  const body = modelRequest(turn, input, compact);
  for (let attempt = 0; ; attempt++) {
    turn.signal.throwIfAborted();
    const items: InputItem[] = [];
    const ws =
      turn.settings.websockets &&
      (websocketCooldown.get(turn.settings) ?? 0) <= Date.now();
    const frame = ws
      ? websocketFrame(
          turn.history,
          body,
          turn.context.length +
            Number(body.input[0]?.type === "additional_tools"),
        )
      : undefined;
    if (!ws) forgetResponse(turn.history);
    let streamed = false;
    let messageId: string | undefined;
    let summaryId: string | undefined;
    let phase: string | undefined;
    let plan: ProposalStream | undefined;
    const planning = !compact && turn.options.planMode && turn.ui.plan;
    const hook = await modelHook(turn, attempt, compact);
    try {
      const complete = await turn.system.call<Complete, StreamEvent>(
        ws ? "responses/websocket" : "responses/stream",
        frame?.params ?? body,
        turn.signal,
        (event) => {
          switch (event.type) {
            case "limits":
              observeLimits(turn.state, event.snapshot);
              break;
            case "added":
              if (event.kind === "message") {
                messageId = event.id ?? undefined;
                phase = event.phase ?? undefined;
                if (planning)
                  plan = new ProposalStream(turn.ui, messageId, phase);
              }
              if (!compact && event.kind === "reasoning" && turn.ui.summary) {
                summaryId = event.id || "rs_" + randomUUIDv7();
                turn.ui.summary({ type: "start", id: summaryId });
              }
              break;
            case "summary_part":
            case "summary_delta":
              if (
                summaryId &&
                Number.isSafeInteger(event.index) &&
                event.index >= 0
              ) {
                if (event.type === "summary_part")
                  turn.ui.summary?.({
                    type: "part",
                    id: summaryId,
                    index: event.index,
                  });
                else if (event.text) {
                  streamed = true;
                  turn.ui.summary?.({
                    type: "delta",
                    id: summaryId,
                    index: event.index,
                    text: event.text,
                  });
                }
              }
              break;
            case "delta":
              if (!compact && event.text) {
                streamed = true;
                if (planning)
                  (plan ??= new ProposalStream(turn.ui, messageId, phase)).push(
                    event.text,
                  );
                else turn.ui.delta(event.text, messageId, phase);
              }
              break;
            case "item":
              items.push(event.item);
              if (event.item.type === "message") {
                if (planning)
                  (
                    plan ?? new ProposalStream(turn.ui, messageId, phase)
                  ).complete(textOf(event.item));
                plan = undefined;
                messageId = undefined;
                phase = undefined;
              }
              if (
                !compact &&
                event.item.type === "reasoning" &&
                turn.ui.summary
              ) {
                turn.ui.summary({
                  type: "complete",
                  id: summaryId || event.item.id || "rs_" + randomUUIDv7(),
                  parts: summaryParts(event.item),
                });
                summaryId = undefined;
              }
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
          if (
            item.type !== "tool_search_call" &&
            (typeof item.name !== "string" || !item.name)
          )
            throw Error("missing tool name");
          seen.add(item.call_id);
        }
      }
      frame?.completed(complete.id, items);
      addUsage(turn.usage, complete.usage);
      turn.lastUsage = complete.usage;
      turn.lastTokens =
        (complete.usage?.input_tokens ?? 0) +
        (complete.usage?.output_tokens ?? 0);
      await hook?.(complete);
      return { items, complete };
    } catch (err) {
      if (!turn.signal.aborted) await hook?.(undefined, err);
      turn.signal.throwIfAborted();
      if (
        ws &&
        !streamed &&
        !items.length &&
        [
          "Responses websocket handshake unavailable",
          "Responses websocket input unsupported",
        ].includes(errorText(err))
      ) {
        websocketCooldown.set(turn.settings, Date.now() + 300_000);
        turn.ui.notice("WebSocket 未建立，改用 HTTP 流。");
        attempt--;
        continue;
      }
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
