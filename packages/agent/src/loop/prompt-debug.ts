// Adapted from OpenAI Codex rust-v0.180.0 core/src/prompt_debug.rs and
// context-manager's ContentItemMetadata. Debug metadata is not sent in API
// requests. User text, including text that looks like a tag, stays user text.
import type { Content, InputItem } from "../types.ts";
import type { Turn } from "../turn.ts";
import { message } from "./context.ts";

function kind(turn: Turn, item: InputItem, part: Content) {
  const raw = "text" in part ? part.text : "";
  if (item === turn.context[0]) return "model.base_instructions";
  if (item.role === "user")
    return raw.startsWith("# AGENTS.md")
      ? "agents_md.instructions"
      : "environments.environment_context";
  if (raw === turn.settings.instructions)
    return "generic.developer_instructions";
  if (raw.startsWith("<skills_instructions>"))
    return "host_skills.instructions";
  if (raw.startsWith("<permissions instructions>"))
    return "permissions.instructions";
  if (raw.startsWith("<tools>")) return "tools.deferred_namespaces";
  if (raw.startsWith("<multi_agent_role>"))
    return "multi_agent.role_instructions";
  if (raw.startsWith("<multi_agent_mode>"))
    return "multi_agent.mode_instructions";
  if (raw.startsWith("<collaboration_mode>"))
    return "collaboration_mode.instructions";
  return "generic.developer_instructions";
}
function provenance(k: string) {
  switch (k) {
    case "user.text":
    case "user.image":
    case "user.audio":
      return { type: "user" };
    case "host_skills.instructions":
      return { type: "skills" };
    case "agents_md.instructions":
      return { type: "agents_md" };
    case "generic.developer_instructions":
      return {
        type: "developer_instructions",
        from_additional_requirements: false,
      };
    case "tools.deferred_namespaces":
      return { type: "tool", namespace: "tool_search" };
    case "multi_agent.role_instructions":
    case "multi_agent.mode_instructions":
      return { type: "tool", namespace: "collaboration" };
    default:
      return { type: "harness", hook: false };
  }
}

export function promptItems(
  turn: Turn,
  input: { content: Content[]; kinds: string[] },
) {
  const context = turn.context.slice(turn.code ? 0 : 1);
  const result: InputItem[] = [];
  if (turn.code) {
    const tools = turn.router.specs();
    if (tools.length)
      result.push({
        type: "additional_tools",
        id: turn.toolsId,
        role: "developer",
        tools,
      });
  }
  const user = message("user", ...input.content);
  if (input.content.length) context.push(user);
  for (const item of context) {
    if (!item.content?.length) continue;
    const kinds =
      item === user
        ? input.kinds
        : item.content.map((c) => kind(turn, item, c));
    result.push({
      ...item,
      internal_chat_message_metadata_passthrough: {
        turn_id: "auto-compact-0",
        create_time: (performance.timeOrigin + performance.now()) / 1000,
        content_item_kinds: kinds,
        content_item_metadata: kinds.map((k) => ({
          provenance: provenance(k),
        })),
      },
    });
  }
  return result;
}
