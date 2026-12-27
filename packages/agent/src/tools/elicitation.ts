// Port of Codex rust-v0.180.0 codex-mcp/src/elicitation.rs and
// app-server/src/bespoke_event_handling.rs (Apache-2.0).
import type { McpServerElicitationRequestResponse as Answer } from "@codex-v2/McpServerElicitationRequestResponse";
import type { Requests } from "../system.ts";
import {
  record,
  type Dict,
  type Interaction,
  type McpField,
  type McpInput,
} from "../types.ts";

export function mcpChoices(field: McpField): string[] | undefined {
  if (field.type === "array")
    return "enum" in field.items
      ? field.items.enum
      : field.items.anyOf.map((x) => x.const);
  if ("enum" in field) return field.enum;
  if ("oneOf" in field) return field.oneOf.map((x) => x.const);
}

function format(value: string, kind?: string) {
  if (kind === "uri") return URL.canParse(value);
  if (kind === "email") return /^[^@\s]+@[^@\s]+$/.test(value);
  if (kind === "date" || kind === "date-time") {
    const [date, time, ...extra] = value.split(/[tT]/);
    if (
      !date ||
      !/^\d{4}-\d\d-\d\d$/.test(date) ||
      !Number.isFinite(Date.parse(date)) ||
      new Date(date).toISOString().slice(0, 10) !== date
    )
      return false;
    if (kind === "date") return time === undefined;
    return (
      !!time &&
      !extra.length &&
      /^\d\d:\d\d:\d\d(?:\.\d+)?(?:[zZ]|[+-]\d\d:\d\d)$/.test(time) &&
      Number.isFinite(Date.parse(value))
    );
  }
  return !kind;
}

// RMCP parses the schema on ingress. Validate client values independently:
// hidden fields and defaults must never become implicit answers.
export function validMcpField(field: McpField, value: unknown): boolean {
  switch (field.type) {
    case "boolean":
      return typeof value === "boolean";
    case "number":
    case "integer":
      return (
        typeof value === "number" &&
        Number.isFinite(value) &&
        (field.type === "number" || Number.isSafeInteger(value)) &&
        value >= (field.minimum ?? -Infinity) &&
        value <= (field.maximum ?? Infinity)
      );
    case "string": {
      if (typeof value !== "string") return false;
      const choices = mcpChoices(field);
      if (choices) return choices.includes(value);
      const size = [...value].length;
      return (
        (!("minLength" in field) || size >= Number(field.minLength)) &&
        (!("maxLength" in field) || size <= Number(field.maxLength)) &&
        (!("format" in field) || format(value, field.format))
      );
    }
    case "array": {
      if (
        !Array.isArray(value) ||
        new Set(value).size !== value.length ||
        value.length < Number(field.minItems ?? 0) ||
        value.length > Number(field.maxItems ?? Infinity)
      )
        return false;
      const options = new Set(mcpChoices(field));
      return value.every((x) => typeof x === "string" && options.has(x));
    }
    default:
      return false;
  }
}

const decline: Answer = { action: "decline", content: null, _meta: null };
export function mcpAnswer(request: McpInput, result?: Dict): Answer {
  if (result?.action === "cancel") return { ...decline, action: "cancel" };
  if (result?.action !== "accept") return decline;
  if (request.mode === "url")
    return { action: "accept", content: {}, _meta: null };
  const { properties, required = [] } = request.requestedSchema;
  const input = result.content ?? {};
  if (
    !record(input) ||
    Buffer.byteLength(JSON.stringify(input)) > 65536 ||
    required.some((key) => !Object.hasOwn(input, key)) ||
    Object.entries(input).some(
      ([key, v]) =>
        !Object.hasOwn(properties, key) ||
        !properties[key] ||
        !validMcpField(properties[key], v),
    )
  )
    return decline;
  return { action: "accept", content: input as Answer["content"], _meta: null };
}

type Prompt = {
  threadId: string;
  turnId: string | null;
  elicit: NonNullable<Interaction["elicit"]>;
};
type Event = { call: number; id: number } & (
  { type: "input"; params: McpInput } | { type: "closed" }
);

async function answer(
  prompt: Prompt,
  server: string,
  params: McpInput,
  signal: AbortSignal,
): Promise<Answer> {
  if (
    Buffer.byteLength(JSON.stringify(params)) > 65536 ||
    !params.message.trim()
  )
    return decline;
  if (params.mode === "url") {
    const url = new URL(params.url);
    if (
      url.protocol !== "https:" ||
      url.username ||
      url.password ||
      /[\p{C}\s]/u.test(params.url)
    )
      return decline;
  } else if (
    params.mode !== "form" ||
    Object.keys(params.requestedSchema.properties).length > 64
  )
    return decline;
  const request: McpInput = {
    ...params,
    _meta: params._meta ?? null,
    threadId: prompt.threadId,
    turnId: prompt.turnId,
    serverName: server,
    environmentId: null,
  };
  return mcpAnswer(request, await prompt.elicit(request, signal));
}

export async function callMcp(
  system: Requests,
  server: string,
  tool: string,
  args: Dict,
  signal: AbortSignal,
  prompt?: Prompt,
  meta?: Dict,
) {
  let dialog: AbortController | undefined;
  try {
    return await system.call<Dict, Event>(
      "mcp/call",
      { server, tool, arguments: args, interactive: !!prompt, meta },
      signal,
      (event) => {
        dialog?.abort();
        if (event.type !== "input" || !prompt) return;
        dialog = new AbortController();
        const input = AbortSignal.any([signal, dialog.signal]);
        const { call, id, params } = event;
        void answer(prompt, server, params, input)
          .catch(() => decline)
          .then(async (response) => {
            if (!input.aborted)
              await system.call(
                "mcp/answer",
                { server, call, id, response },
                input,
              );
          })
          .catch(() => {
            /* The original call owns failure and cancellation. */
          });
      },
    );
  } finally {
    dialog?.abort();
  }
}
