import { readFileSync } from "node:fs";
import type { ToolSpec } from "./types.ts";

export interface Model {
  slug: string;
  auto_review_model_override?: string | null;
  display_name: string;
  description: string;
  input_modalities: ("text" | "image" | "audio")[];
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
  default_reasoning_level: string;
  supported_reasoning_levels: { effort: string; description: string }[];
  apply_patch_tool_type: string;
  truncation_policy: { mode: string; limit: number };
  model_messages: {
    instructions_template?: string;
    collaboration_modes?: Record<string, string> | null;
  };
}
interface Assets {
  version: string;
  codex: string;
  commit: string;
  models: Model[];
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
export const defaultModel = assets.models.find(
  (m) => m.visibility === "list",
)!.slug;
export function modelInfo(slug: string): Model {
  const exact = assets.models.find((m) => m.slug === slug);
  if (exact) return exact;
  const base =
    assets.models.find((m) => slug.startsWith(m.slug + "-")) ??
    assets.models.find((m) => m.slug === "gpt-5.5")!;
  return { ...base, slug, display_name: slug };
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
