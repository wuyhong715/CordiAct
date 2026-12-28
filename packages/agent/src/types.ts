// Adapted from OpenAI Codex rust-v0.181.0-alpha.32, codex-rs/protocol/src/models.rs
// and codex-rs/exec/src/exec_events.rs (Apache-2.0).
import type { GuardianApprovalReview } from "@codex-v2/GuardianApprovalReview";
import type { Approval, Sandbox } from "@cordiact/sdk";
export type { Approval, Sandbox };
export type Dict = Record<string, unknown>;
export type Content =
  | { type: "input_text" | "output_text"; text: string }
  | { type: "input_image"; image_url: string; detail?: string }
  | { type: "input_image"; file_id: string; detail?: string }
  | { type: "input_audio"; file_id: string }
  | { type: "input_audio"; audio_url: string };
export type InputItem = Dict & {
  type: string;
  role?: string;
  id?: string;
  call_id?: string;
  name?: string;
  namespace?: string;
  phase?: string;
  status?: string;
  content?: Content[];
};
export type Call = InputItem & { call_id: string } & (
    | { type: "function_call" | "custom_tool_call"; name: string }
    | { type: "tool_search_call"; arguments: unknown }
  );
export type ToolResult = string | Content[];
export type ToolSpec = Dict & {
  type: string;
  name?: string;
  description?: string;
  tools?: ToolSpec[];
};
export interface Usage {
  input_tokens: number;
  cached_input_tokens: number;
  cache_write_input_tokens: number;
  output_tokens: number;
  reasoning_output_tokens: number;
}
export const zeroUsage = (): Usage => ({
  input_tokens: 0,
  cached_input_tokens: 0,
  cache_write_input_tokens: 0,
  output_tokens: 0,
  reasoning_output_tokens: 0,
});
export function addUsage(total: Usage, sample?: Partial<Usage> | null) {
  for (const k of Object.keys(total) as (keyof Usage)[])
    total[k] += sample?.[k] ?? 0;
}
export type Item = Dict & { type: string; id: string };
export type ThreadEvent =
  | { type: "thread.started"; thread_id: string }
  | { type: "turn.started" }
  | { type: "turn.completed"; usage: Usage }
  | { type: "turn.failed"; error: { message: string } }
  | { type: "error"; message: string }
  | { type: "item.started" | "item.updated" | "item.completed"; item: Item };
export interface Permissions {
  network: { enabled: true } | null;
  file_system: { read?: string[]; write?: string[] } | null;
}
export interface PermissionRequest {
  callId: string;
  reason?: string;
  cwd: string;
  permissions: Permissions;
}
export interface PermissionDecision {
  scope: "turn" | "session";
  permissions: Permissions;
}
export interface ReviewEvent {
  id: string;
  startedAtMs: number;
  request: ApprovalRequest;
  review: GuardianApprovalReview;
}
export interface ApprovalRequest {
  userOnly?: boolean;
  argv?: string[];
  tty?: boolean;
  files?: string[];
  permissions?: Permissions;
  cwd?: string;
  command?: string;
  sourceId?: string;
  kind: "command" | "patch" | "mcp" | "plugin" | "permissions";
  title: string;
  detail: string;
  explanation?: string;
  unsandboxed: boolean;
}
export type ProposedPlanEvent = { id: string } & (
  { type: "start" } | { type: "delta" | "complete"; text: string }
);
export type SummaryEvent = { id: string } & (
  | { type: "start" }
  | { type: "part"; index: number }
  | { type: "delta"; index: number; text: string }
  | { type: "complete"; parts: string[] }
);
export interface DisplayDetails {
  argv?: string[];
  userShell?: boolean;
  agentActivity?: boolean;
  processId?: string;
  mcp?: { readOnlyHint?: boolean; meta?: unknown };
  summaryStreamed?: boolean;
  summaryParts?: string[];
  changes?: {
    path: string;
    kind: string;
    move_path?: string | null;
    diff: string;
  }[];
  plan?: { step: string; status: string }[];
  explanation?: string;
  cwd?: string;
}
export type McpInput = Extract<
  import("@codex-v2/McpServerElicitationRequestParams").McpServerElicitationRequestParams,
  { mode: "form" | "url" }
>;
export type McpField =
  import("@codex-v2/McpElicitationPrimitiveSchema").McpElicitationPrimitiveSchema;
export interface Interaction {
  readState?(state: import("@codex-v2/ThreadReadState").ThreadReadState): void;
  child?(
    state: import("./turn.ts").SessionState,
    nickname: string,
  ): Interaction;
  hook?(
    method: "hook/started" | "hook/completed",
    turnId: string | null,
    run: Dict,
  ): void;
  childInput?(task: string): void;
  commandDelta?(itemId: string, delta: string): void;
  agentActivity?(
    item: Extract<
      import("@codex-v2/ThreadItem").ThreadItem,
      { type: "subAgentActivity" }
    >,
  ): void;
  elicit?(request: McpInput, signal: AbortSignal): Promise<Dict | undefined>;
  diff?(value: string): void;
  rateLimits?(
    limits: import("@codex-v2/RateLimitSnapshot").RateLimitSnapshot,
  ): void;
  summary?(event: SummaryEvent): void;
  plan?(event: ProposedPlanEvent): void;
  dynamic?(
    request: import("@codex-v2/DynamicToolCallParams").DynamicToolCallParams,
    signal: AbortSignal,
  ): Promise<Dict>;
  reviewMode?(stage: "enter" | "exit", value: string, request?: string): void;
  review?(event: ReviewEvent): void;
  event(
    event: ThreadEvent,
    info?: {
      turnId: string;
      rootTurnId?: string;
      sourceId?: string;
      lastUsage?: Partial<Usage>;
      details?: DisplayDetails;
    },
  ): void;
  delta(value: string, sourceId?: string, phase?: string): void;
  notice(value: string): void;
  drain?(): Content[][];
  permissions?(
    request: PermissionRequest,
    signal: AbortSignal,
  ): Promise<PermissionDecision | undefined>;
  approve(request: ApprovalRequest, signal: AbortSignal): Promise<boolean>;
  ask(
    question: string,
    options: string[],
    signal: AbortSignal,
    questionInfo?: {
      id: string;
      header: string;
      options: { label: string; description: string }[];
      callId: string;
    },
  ): Promise<string | undefined>;
}
export type McpApproval = "approve" | "writes" | "prompt" | "auto";
export function effectiveMcp(c: Settings) {
  const off = new Set(
    (c.packages ?? [])
      .filter((pkg) => c.disabledPluginIds?.includes(pkg.id))
      .flatMap((pkg) => pkg.servers),
  );
  return (c.mcp_servers ?? []).filter((s) => !off.has(s.name));
}
export interface McpServer {
  name: string;
  transport: "stdio" | "streamable_http";
  required: boolean;
  enabled: boolean;
  parallel?: boolean | null;
  approval?: McpApproval | null;
  enabled_tools?: string[] | null;
  disabled_tools?: string[] | null;
  tools?: Record<
    string,
    { approval_mode?: McpApproval; output_token_limit?: number }
  > | null;
}
export interface Memories {
  version: "v1" | "v2";
  dual_write: boolean;
  disable_on_external_context: boolean;
  generate_memories: boolean;
  use_memories: boolean;
  dedicated_tools: boolean;
  max_raw_memories_for_consolidation: number;
  max_unused_days: number;
  max_rollout_age_days: number;
  max_rollouts_per_startup: number;
  min_rollout_idle_hours: number;
  min_rate_limit_remaining_percent: number;
  extract_model: string | null;
  consolidation_model: string | null;
  consolidation_service_tier: string;
}
export type PermissionChange = {
  runtime_workspace_roots?: string[];
  permission_profile?: string;
  sandbox?: Sandbox;
  sandbox_policy?: import("@codex-v2/SandboxPolicy").SandboxPolicy;
  approval?: Approval;
  reviewer?: Settings["reviewer"] | "guardian_subagent";
};
export type Access = Pick<
  Settings,
  "approval" | "reviewer" | "permissions" | "sandbox"
>;

export interface SkillSelection {
  name: string;
  path: string;
}
export interface Settings {
  modelCatalog?: import("./assets.ts").ModelCatalog | null;
  chatgptCatalog?: boolean;
  providerCatalog?: boolean;
  catalogOriginator?: string;
  skills?: {
    include_instructions?: boolean;
    bundled?: { enabled: boolean };
    catalog_layout?: string;
    max_context_tokens?: number;
    config?: { path?: string; name?: string; enabled: boolean }[];
  } | null;
  memories?: Memories | null;
  root: string;
  home: string;
  trusted: boolean;
  model: string | null;
  review_model?: string | null;
  provider: string;
  effort: string | null;
  verbosity: string | null;
  personality: string | null;
  reasoning_summary: string | null;
  web_search: "disabled" | "cached" | "indexed" | "live" | null;
  service_tier?: string | null;
  search_options?: {
    filters?: { allowed_domains?: string[] };
    user_location?: Record<string, string>;
    search_context_size?: string;
  } | null;
  untrusted?: boolean;
  shell: string;
  sandbox: Sandbox;
  permissions?: {
    active: { id: string; extends: string | null } | null;
    network_access: boolean;
    exclude_slash_tmp: boolean;
    exclude_tmpdir_env_var: boolean;
    writable_roots: string[];
    workspace_roots?: string[];
    additional_writable_roots?: string[];
    profiles: { id: string; description: string | null; allowed: boolean }[];
    rules:
      | {
          access: string;
          target: { path?: string; glob?: string; special?: { kind: string } };
        }[]
      | null;
  };
  approval: Approval;
  reviewer?: "auto_review" | "user";
  auto_review?: { policy: string | null; timeout_ms: number };
  instructions: string | null;
  compact_prompt: string | null;
  model_context_window: number | null;
  model_auto_compact_token_limit: number | null;
  project_doc_max_bytes: number | null;
  project_doc_fallback_filenames: string[] | null;
  stream_retries: number;
  websockets: boolean;
  agents?: {
    enabled?: boolean | null;
    max_depth?: number | null;
    max_threads?: number | null;
    default_model?: string | null;
    default_effort?: string | null;
    disable_native_tools?: boolean | null;
    disable_direct_message?: boolean | null;
    v2_slots?: number | null;
    v2_enabled?: boolean | null;
    root_text?: string | null;
    child_text?: string | null;
    mode_hint?: string | null;
    wait_enabled?: boolean | null;
    model_overrides?: boolean | null;
    wait_min?: number | null;
    wait_max?: number | null;
    wait_default?: number | null;
  };
  update_plan?: boolean | null;
  user_input?: boolean | null;
  features: Record<string, boolean> | null;
  history: string | null;
  mcp_servers: McpServer[] | null;
  packages?: import("./market/activation.ts").Package[];
  disabledPluginIds?: string[];
  hookConfig?: Dict | null;
  ignoreUserConfig?: boolean;
  bypassHookTrust?: boolean;
}
export interface Goal {
  threadId: string;
  objective: string;
  status:
    | "active"
    | "paused"
    | "complete"
    | "blocked"
    | "budget_limited"
    | "usage_limited";
  tokenBudget: number | null;
  tokensUsed: number;
  timeUsedSeconds: number;
  createdAt: number;
  updatedAt: number;
}
export interface SessionOptions {
  /** User profile name. The default profile is the built-in Codex composition. */
  profile?: string;
  launch?: {
    source: "exec" | "cli" | "appServer";
    threadSource?: string;
    explicit?: string[];
  };
  structured?: boolean;
  side?: boolean;
  dynamicTools?: import("@codex-v2/DynamicToolSpec").DynamicToolSpec[];
  isolated?: boolean;
  noEnvironment?: boolean;
  planMode?: boolean;
  collaborationInstructions?: string;
  memoryFor?: "extraction" | "consolidation";
  reviewerFor?: { threadId: string; turnId: string };
  codeReviewFor?: { threadId: string; turnId: string };
  baseInstructions?: string;
  model: string;
  effort?: string;
  search?: "disabled" | "cached" | "indexed" | "live";
  interactive: boolean;
  ephemeral: boolean;
  subagents: boolean;
  agentVersion?: "v1" | "v2";
  parent?: { threadId: string; turnId: string };
  schema?: Dict;
  maxSteps?: number;
  serviceTier?: string;
  serviceTierForTurn?: string;
}
export type StreamEvent =
  | { type: "limits"; snapshot: import("./loop/rate-limits.ts").WireLimits }
  | { type: "created"; id: string }
  | { type: "model"; model: string }
  | { type: "added"; kind: string; id?: string | null; phase?: string | null }
  | { type: "delta"; text: string }
  | { type: "summary_part"; index: number }
  | { type: "summary_delta"; text: string; index: number }
  | { type: "item"; item: InputItem };
export function summaryParts(item: InputItem) {
  if (item.type !== "reasoning" || !Array.isArray(item.summary)) return [];
  return item.summary.flatMap((part) =>
    record(part) &&
    part.type === "summary_text" &&
    typeof part.text === "string"
      ? [part.text]
      : [],
  );
}
export interface Complete {
  id: string;
  usage?: Usage;
  end_turn: boolean | null;
}
export function record(value: unknown): value is Dict {
  return !!value && typeof value === "object" && !Array.isArray(value);
}
export function object(value: unknown): Dict {
  if (!record(value)) throw Error("expected a JSON object");
  return value;
}
export function string(value: unknown, label = "value"): string {
  if (typeof value !== "string") throw Error(`${label} must be a string`);
  return value;
}
export function integer(
  value: unknown,
  fallback: number,
  min = 0,
  max = Number.MAX_SAFE_INTEGER,
): number {
  if (value == null) return fallback;
  if (
    typeof value !== "number" ||
    !Number.isSafeInteger(value) ||
    value < min ||
    value > max
  )
    throw Error(`expected an integer from ${min} to ${max}`);
  return value;
}
export const errorText = (err: unknown) =>
  err instanceof Error ? err.message : String(err);
export function aborted(): Error {
  return new DOMException("interrupted", "AbortError");
}
export function textOf(item: InputItem): string {
  return (item.content ?? [])
    .flatMap((c) =>
      c.type === "output_text" || c.type === "input_text" ? [c.text] : [],
    )
    .join("");
}
export function isCall(item: InputItem): item is Call {
  return (
    item.type === "function_call" ||
    item.type === "custom_tool_call" ||
    item.type === "tool_search_call"
  );
}
