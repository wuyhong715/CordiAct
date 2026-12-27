// Codex rust-v0.180.0 core/src/session/turn.rs and app-server thread settings.
// Only durable selections belong in a turn context. Process handles, command
// consents, session grants, credentials and one-turn overrides stay in memory.
import type { Requests } from "../system.ts";
import type {
  Access,
  PermissionChange,
  SessionOptions,
  Settings,
} from "../types.ts";
import type { History } from "./history.ts";

export interface TurnPreferences {
  root: string;
  model: string;
  effort?: string;
  summary?: string;
  tier?: string;
  plan: boolean;
  sandbox: Settings["sandbox"];
  profile?: string;
  approval: Settings["approval"];
  reviewer: Settings["reviewer"];
  trusted: boolean;
  disabledPluginIds?: string[];
}

export function turnPreferences(
  settings: Settings,
  options: SessionOptions,
): TurnPreferences | undefined {
  if (!options.launch || options.isolated || options.side || options.ephemeral)
    return;
  return {
    root: settings.root,
    model: options.model,
    effort: options.effort ?? settings.effort ?? undefined,
    summary: settings.reasoning_summary ?? undefined,
    tier: options.serviceTier,
    plan: !!options.planMode,
    sandbox: settings.sandbox,
    profile: settings.permissions?.active?.id,
    approval: settings.approval,
    reviewer: settings.reviewer,
    trusted: settings.trusted,
    disabledPluginIds: settings.disabledPluginIds,
  };
}

export async function restorePreferences(
  system: Requests,
  settings: Settings,
  options: SessionOptions,
  history: History,
  selectedModel: string,
  fork: boolean,
) {
  const saved = history.preferences;
  if (!saved || !options.launch) return;
  const explicit = new Set(options.launch.explicit);
  if (!fork) {
    if (!selectedModel && !explicit.has("model")) options.model = saved.model;
    if (!explicit.has("model_reasoning_effort")) options.effort = saved.effort;
    if (!explicit.has("model_reasoning_summary"))
      settings.reasoning_summary = saved.summary ?? null;
    if (!explicit.has("service_tier")) options.serviceTier = saved.tier;
    options.planMode = saved.plan === true;
    if (Array.isArray(saved.disabledPluginIds))
      settings.disabledPluginIds ??= saved.disabledPluginIds.filter(
        (id) => typeof id === "string",
      );
  }
  // Recompile the profile under today's policy, only for the same host root
  // and trust choice. Moving a thread never moves filesystem privileges.
  if (
    saved.root !== settings.root ||
    settings.trusted !== saved.trusted ||
    settings.untrusted
  )
    return;
  const change: PermissionChange = {};
  if (!explicit.has("sandbox_mode") && !explicit.has("default_permissions")) {
    if (saved.profile) {
      if (saved.profile !== settings.permissions?.active?.id)
        change.permission_profile = saved.profile;
    } else if (
      saved.sandbox !== settings.sandbox ||
      settings.permissions?.active
    )
      change.sandbox = saved.sandbox;
  }
  if (!explicit.has("approval_policy") && saved.approval !== settings.approval)
    change.approval = saved.approval;
  if (
    !explicit.has("approvals_reviewer") &&
    saved.reviewer &&
    saved.reviewer !== settings.reviewer
  )
    change.reviewer = saved.reviewer;
  if (Object.keys(change).length)
    Object.assign(
      settings,
      await system.call<Access>("permissions/select", change),
    );
}
