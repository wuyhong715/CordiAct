// Catalog lookup and fallback from OpenAI Codex rust-v0.180.0
// models-manager/src/{manager,model_info}.rs (Apache-2.0).
import { readFileSync } from "node:fs";
import type { ToolSpec } from "./types.ts";

export interface Model {
  slug: string;
  synthetic?: boolean;
  supports_search_tool?: boolean;
  supports_image_detail_original?: boolean;
  use_responses_lite?: boolean;
  include_skills_usage_instructions?: boolean;
  default_reasoning_summary?: string;
  web_search_tool_type?: "text" | "text_and_image";
  auto_review_model_override?: string | null;
  display_name: string;
  description: string;
  input_modalities: ("text" | "image" | "audio")[];
  experimental_supported_tools?: string[] | null;
  multi_agent_version?: "v1" | "v2" | "disabled";
  additional_speed_tiers?: string[];
  service_tiers?: { id: string; name: string; description: string }[];
  default_service_tier?: string | null;
  model_specialty?: string | null;
  visibility: string;
  tool_mode: string | null;
  context_window: number;
  auto_compact_token_limit?: number | null;
  supports_parallel_tool_calls: boolean;
  supports_reasoning_summary_parameter: boolean;
  support_verbosity: boolean;
  default_verbosity?: string;
  default_reasoning_level?: string;
  supported_reasoning_levels: { effort: string; description: string }[];
  apply_patch_tool_type?: string;
  truncation_policy: { mode: string; limit: number };
  model_messages: {
    permissions?: Record<string, string | null> | null;
    approvals?: Record<string, string | null> | null;
    multi_agent?: {
      role?: { root?: string | null; subagent?: string | null } | null;
      mode?: {
        explicit?: string | null;
        proactive?: string | null;
        hint_text?: string | null;
      } | null;
    } | null;
    instructions_template?: string;
    collaboration_modes?: Record<string, string | null> | null;
  };
}
interface Assets {
  skillFiles: Record<string, string>;
  version: string;
  codex: string;
  commit: string;
  models: (Model & {
    priority: number;
    default_reasoning_level: string;
    availability_nux?: { message: string } | null;
    upgrade?: {
      model: string;
      migration_markdown: string | null;
      retirement_at: number | null;
    } | null;
  })[];
  features: Omit<
    import("@codex-v2/ExperimentalFeature").ExperimentalFeature,
    "enabled"
  >[];
  featureAliases: Record<string, string>;
  prompts: Record<string, string>;
  permissions: { request: ToolSpec; exec: Record<string, unknown> };
  memories: ToolSpec;
  guardian: { contract: string; format: Record<string, unknown> };
  resources: ToolSpec[];
  auxiliary: { list: ToolSpec; collaboration: ToolSpec; deferred: ToolSpec[] };
  tools: { direct: ToolSpec[]; code: ToolSpec[] };
}
const location = import.meta.url.endsWith("assets.ts")
  ? "../../../dist/codex.json"
  : "./codex.json";
export const assets: Assets = JSON.parse(
  readFileSync(new URL(location, import.meta.url), "utf8"),
);
export const bundledModels = assets.models;
assets.models = assets.models.toSorted((a, b) => a.priority - b.priority);
const prefixes = assets.models.toSorted(
  (a, b) => b.slug.length - a.slug.length,
);
export const defaultModel = assets.models.find(
  (m) => m.visibility === "list",
)!.slug;
export function modelInfo(slug: string): Model {
  const match = (name: string) => prefixes.find((m) => name.startsWith(m.slug));
  const suffix = /^[a-zA-Z0-9_-]+\/([^/]+)$/.exec(slug)?.[1];
  const base = match(slug) ?? (suffix ? match(suffix) : undefined);
  if (base)
    return base.slug === slug ? base : { ...base, slug, display_name: slug };
  return {
    slug,
    synthetic: true,
    include_skills_usage_instructions: false,
    display_name: slug,
    description: "",
    visibility: "none",
    input_modalities: ["text", "image"],
    tool_mode: null,
    context_window: 272000,
    default_reasoning_summary: "auto",
    supported_reasoning_levels: [],
    supports_search_tool: false,
    web_search_tool_type: "text",
    supports_parallel_tool_calls: true,
    supports_reasoning_summary_parameter: true,
    support_verbosity: false,
    truncation_policy: { mode: "bytes", limit: 10000 },
    model_messages: { instructions_template: assets.prompts.default! },
  };
}
export function prompt(key: string) {
  const value = assets.prompts[key];
  if (value === undefined) throw Error("missing release prompt " + key);
  return value.trimEnd();
}
export function directSpec(name: string): ToolSpec {
  const spec = assets.tools.direct.find(
    (tool) => tool.name === name || tool.type === name,
  );
  if (!spec) throw Error("missing release tool " + name);
  return structuredClone(spec);
}
