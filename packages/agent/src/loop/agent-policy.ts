// Port of OpenAI Codex rust-v0.180.0 core/src/session/multi_agents.rs,
// prompts/src/{multi_agent_instructions,model_messages/multi_agent}.rs and
// core/src/config/mod.rs. Agent protocol and code mode are independent.
import { assets } from "../assets.ts";
import type { Turn } from "../turn.ts";
import { checklistEnabled, withoutChecklist } from "./collaboration.ts";
import { message, text } from "./context.ts";

export function agentVersion(turn: Turn): "v1" | "v2" | "disabled" {
  const { settings, options, model } = turn;
  if (
    !options.subagents ||
    options.isolated ||
    settings.features?.multi_agent === false
  )
    return "disabled";
  if (options.agentVersion) return options.agentVersion;
  if (settings.agents?.v2_enabled || settings.features?.multi_agent_v2 === true)
    return "v2";
  if (settings.agents?.enabled === false) return "disabled";
  return model.multi_agent_version ?? "v1";
}

export function agentLimit(turn: Turn) {
  const c = turn.settings.agents;
  if (agentVersion(turn) === "v2")
    return c?.v2_slots != null ? c.v2_slots - 1 : (c?.max_threads ?? 3);
  return c?.max_threads ?? 6;
}

const released = (key: string) => assets.prompts["agents/" + key]!;
function role(turn: Turn) {
  const c = turn.settings.agents;
  const child = turn.state.path !== "/root";
  const custom = child ? c?.child_text : c?.root_text;
  if (custom != null) return custom;
  const key = child ? "subagent" : "root";
  const base =
    turn.model.model_messages.multi_agent?.role?.[key] ?? released(key);
  if (!base) return "";
  const slots = agentLimit(turn) + 1;
  const concurrency = `There are ${slots} available concurrency slots, meaning that up to ${slots} agents can be active at once, including you.`;
  const body = checklistEnabled(turn.settings) ? base : withoutChecklist(base);
  const wait = c?.wait_enabled === false ? "" : released("wait") + "\n\n";
  const directOnly =
    agentVersion(turn) === "v2" &&
    turn.model.multi_agent_tools_in_code_mode !== true
      ? released("direct_only")
      : "";
  const overrides =
    c?.model_overrides === false ? "" : "\n\n" + released("overrides");
  return (
    body +
    "\n" +
    directOnly +
    released("shared") +
    "\n" +
    wait +
    concurrency +
    overrides
  );
}

export function agentContext(turn: Turn) {
  if (agentVersion(turn) !== "v2" || turn.settings.agents?.disable_native_tools)
    return [];
  const model = turn.model;
  const roleText = role(turn);
  const mode = model.model_messages.multi_agent?.mode;
  const effort =
    turn.options.effort ??
    turn.settings.effort ??
    model.default_reasoning_level;
  const policy = effort === "ultra" ? "proactive" : "explicit";
  const body =
    turn.settings.agents?.mode_hint ??
    mode?.hint_text ??
    mode?.[policy] ??
    released(policy);
  const items = [];
  if (roleText)
    items.push(
      message(
        "developer",
        text(
          roleText.startsWith("<multi_agent_role>") &&
            roleText.endsWith("</multi_agent_role>")
            ? roleText
            : "<multi_agent_role>" + roleText + "</multi_agent_role>",
        ),
      ),
    );
  items.push(
    message(
      "developer",
      text("<multi_agent_mode>" + body + "</multi_agent_mode>"),
    ),
  );
  return items;
}
