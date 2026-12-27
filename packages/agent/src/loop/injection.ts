// Port of OpenAI Codex rust-v0.180.0 app-server/src/request_processors/
// turn_processor.rs, protocol/src/turn_input.rs, core/src/codex_thread.rs
// and session/inject.rs (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import type { ResponseItem } from "@codex-protocol/ResponseItem";
import {
  object,
  string,
  type Content,
  type Dict,
  type InputItem,
  errorText,
} from "../types.ts";

export type Retention =
  "default" | "always" | "alwaysInThread" | "alwaysInChildren";
export type Injection = { item: InputItem; retention: Retention };

const optional = (v: unknown) => (v == null ? undefined : string(v));
function required(value: unknown) {
  const s = string(value);
  if (!s.trim()) throw Error("missing identifier");
  return s;
}
function content(raw: unknown, agent = false): Content[] {
  if (!Array.isArray(raw)) throw Error("expected a content array");
  return raw.map((c) => {
    const part = object(c);
    if (part.type === "input_text" || (!agent && part.type === "output_text"))
      return { type: part.type, text: string(part.text) };
    if (!agent && part.type === "input_image") {
      const url = string(part.image_url);
      if (
        !/^data:image\/(jpeg|jpg|png|webp|gif);base64,[a-zA-Z0-9+\/=]+$/.test(
          url,
        )
      )
        throw Error("only inline images are supported");
      const detail = optional(part.detail);
      if (detail && !["low", "high", "auto", "original"].includes(detail))
        throw Error("invalid image detail");
      return { type: "input_image", image_url: url, detail };
    }
    throw Error("unsupported content item");
  });
}

// Copy only fields declared by the public response item types. A history
// entry must never be routed as a live action, configuration edit or grant.
function parseItem(raw: Dict): InputItem {
  const id = (prefix: string) =>
    raw.id == null ? prefix + "_" + randomUUIDv7() : required(raw.id);
  const type = string(raw.type) as ResponseItem["type"];
  const namespace = optional(raw.namespace);
  const status = optional(raw.status);
  if (raw.encrypted_content != null || raw.encrypted_function_args != null)
    throw Error("expected plaintext history");
  switch (type) {
    case "message": {
      const role = string(raw.role);
      if (!["user", "assistant", "developer"].includes(role))
        throw Error("unsupported message role");
      const phase = optional(raw.phase);
      if (
        phase != null &&
        !["commentary", "partial_answer", "final_answer"].includes(phase)
      )
        throw Error("invalid message phase");
      return {
        type,
        id: id("msg"),
        role,
        content: content(raw.content),
        status,
        phase,
      };
    }
    case "agent_message":
      return {
        type,
        id: id("amsg"),
        author: required(raw.author),
        recipient: required(raw.recipient),
        content: content(raw.content, true),
      };
    case "function_call":
    case "custom_tool_call": {
      const data =
        type === "function_call"
          ? { arguments: string(raw.arguments) }
          : { input: string(raw.input) };
      return {
        type,
        id: id(type === "function_call" ? "fc" : "ctc"),
        call_id: required(raw.call_id),
        name: required(raw.name),
        namespace,
        status,
        ...data,
      };
    }
    case "function_call_output":
    case "custom_tool_call_output": {
      const call_id =
        type === "function_call_output" && raw.call_id == null
          ? undefined
          : required(raw.call_id);
      return {
        type,
        id: id(type === "function_call_output" ? "fco" : "ctco"),
        call_id,
        name: optional(raw.name),
        namespace: type === "function_call_output" ? namespace : undefined,
        output:
          typeof raw.output === "string" ? raw.output : content(raw.output),
      };
    }
    default:
      throw Error("unsupported response item type");
  }
}

export function injections(values: unknown): Injection[] {
  if (!Array.isArray(values) || !values.length)
    throw Error("items must not be empty");
  const parsed = values.map((raw, index): Injection => {
    try {
      const v = object(raw);
      const wrapped = !("type" in v);
      const retention = wrapped ? v.retention : "default";
      if (
        retention !== "default" &&
        retention !== "always" &&
        retention !== "alwaysInThread" &&
        retention !== "alwaysInChildren"
      )
        throw Error("invalid retention");
      return { item: parseItem(wrapped ? object(v.item) : v), retention };
    } catch (e) {
      throw Error(
        `items[${index}] is not a valid response item: ${errorText(e)}`,
      );
    }
  });
  for (let index = 0; index < parsed.length; index++) {
    const { item, retention } = parsed[index]!;
    if (retention === "default" || !item.call_id) continue;
    const next = parsed[index + 1];
    if (
      !next ||
      next.retention !== retention ||
      next.item.call_id !== item.call_id ||
      next.item.type !== item.type + "_output"
    )
      throw Error(
        `items[${index}]: retained tool calls and outputs must be adjacent in the same request, call first, with the same retention policy`,
      );
    index++;
  }
  return parsed;
}
