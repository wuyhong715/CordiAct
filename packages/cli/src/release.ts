// OpenAI Codex rust-v0.180.0 cli/src/main.rs::run_debug_models_command,
// protocol/src/openai_models.rs and the released clap completions (Apache-2.0).
import { gunzipSync } from "node:zlib";
import { bundledModels, record, object, type Dict } from "@cordiact/agent";
import completions from "../../../upstream/codex/completion.json" with { type: "json" };

export function completion(shell = "bash") {
  if (!Object.hasOwn(completions, shell)) throw Error("unsupported shell");
  const compressed = completions[shell as keyof typeof completions];
  const script = gunzipSync(Buffer.from(compressed, "base64"), {
    maxOutputLength: 512 * 1024,
  }).toString();
  // Change the binary and generated function names. Keep protocol names
  // such as codex/sandbox-state and server-side variables unchanged.
  return script
    .replaceAll(/codex(?!\/)/g, "cordiact")
    .replaceAll("CODEX_HOME", "CORDIACT_HOME");
}

const fields =
  `slug display_name description default_reasoning_level supported_reasoning_levels
shell_type visibility supported_in_api priority additional_speed_tiers service_tiers default_service_tier
availability_nux upgrade model_specialty model_messages include_skills_usage_instructions
include_plugin_usage_instructions include_apps_usage_instructions default_reasoning_summary
support_verbosity default_verbosity apply_patch_tool_type web_search_tool_type truncation_policy
supports_image_detail_original context_window max_context_window comp_hash effective_context_window_percent
experimental_supported_tools input_modalities supports_search_tool supports_experimental_context
use_responses_lite supports_reasoning_effort_updates node_repl_auto_review_required node_repl_disabled
tool_mode multi_agent_version multi_agent_reasoning_effort base_instructions`.split(
    /\s+/,
  );
const optional = new Set([
  "model_specialty",
  "default_service_tier",
  "tool_mode",
  "multi_agent_version",
  "multi_agent_reasoning_effort",
]);
const nonNull = (d: Dict) =>
  Object.fromEntries(Object.entries(d).filter(([, v]) => v != null));

function serializeModel(source: unknown) {
  const raw = object(source);
  const messages: Dict = {
    approvals: null,
    collaboration_modes: null,
    auto_review: null,
    permissions: null,
    multi_agent: null,
    ...nonNull(object(raw.model_messages ?? {})),
  };
  if (record(messages.auto_review)) {
    const review = nonNull(messages.auto_review);
    messages.auto_review = {
      policy: null,
      policy_template: null,
      rejection_instructions: null,
      timeout_instructions: null,
      ...review,
    };
  }
  if (record(messages.guardian_v2))
    messages.guardian_v2 = nonNull(messages.guardian_v2);
  if (record(messages.token_budget))
    messages.token_budget = {
      enabled: false,
      use_history_notes_extension: false,
      ...messages.token_budget,
    };
  const row: Dict = {
    supports_experimental_context: false,
    supports_reasoning_effort_updates: false,
    effective_context_window_percent: 95,
    ...raw,
    shell_type: "unified_exec",
    upgrade: record(raw.upgrade) ? nonNull(raw.upgrade) : null,
    model_messages: messages,
    base_instructions:
      raw.base_instructions ?? messages.instructions_template ?? "",
  };
  return Object.fromEntries(
    fields
      .filter((k) => !optional.has(k) || row[k] != null)
      .map((k) => [k, row[k]]),
  );
}
export function modelCatalog(models: unknown[] = bundledModels) {
  return { models: models.map(serializeModel) };
}
