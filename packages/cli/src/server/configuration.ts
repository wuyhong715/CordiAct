// Adapted from OpenAI Codex rust-v0.180.0, app-server/src/
// config_manager_service.rs and config/src/fingerprint.rs (Apache-2.0).
import { isAbsolute } from "node:path";
import type { Config } from "@codex-v2/Config";
import type { ConfigEdit } from "@codex-v2/ConfigEdit";
import type { ConfigLayer } from "@codex-v2/ConfigLayer";
import type { ConfigLayerMetadata } from "@codex-v2/ConfigLayerMetadata";
import type { ConfigReadResponse } from "@codex-v2/ConfigReadResponse";
import type { ConfigRequirementsReadResponse } from "@codex-v2/ConfigRequirementsReadResponse";
import type { ConfigWriteResponse } from "@codex-v2/ConfigWriteResponse";
import type { JsonValue } from "@codex-protocol/serde_json/JsonValue";
import {
  object,
  string,
  record,
  type Dict,
  type Settings,
  type System,
} from "@cordiact/agent";
import { answer, RpcError } from "./connection.ts";
import type { Host, Session } from "./session.ts";

interface Layer {
  config: Record<string, JsonValue>;
  version: string;
}
interface Snapshot {
  file: string;
  config: Partial<Config>;
  user: Layer;
  flags: Layer;
}
interface Commit {
  file: string;
  version: string;
  paths: string[][];
  flags: Layer;
  effective: Record<string, JsonValue>;
  preview: Settings;
}

function read(snapshot: Snapshot, params: Dict) {
  const { file, user, flags } = snapshot;
  const layers: ConfigLayer[] = [
    {
      name: { type: "user", file, profile: null },
      ...user,
      disabledReason: null,
    },
  ];
  if (Object.keys(flags.config).length)
    layers.unshift({
      name: { type: "sessionFlags" },
      ...flags,
      disabledReason: null,
    });
  const origins: ConfigReadResponse["origins"] = Object.create(null);
  function visit(value: unknown, path: string[], meta: ConfigLayerMetadata) {
    if (record(value) || Array.isArray(value)) {
      for (const [key, child] of Object.entries(value))
        visit(child, [...path, key], meta);
    } else origins[path.join(".")] = meta;
  }
  if (params.excludeOrigins !== true)
    for (const { name, version, config } of layers.toReversed())
      visit(config, [], { name, version });
  // Do not advertise upstream compiled defaults that are unavailable in this build.
  const config = {
    model: null,
    review_model: null,
    model_context_window: null,
    model_auto_compact_token_limit: null,
    model_auto_compact_token_limit_scope: null,
    model_provider: null,
    approval_policy: null,
    approvals_reviewer: null,
    sandbox_mode: null,
    sandbox_workspace_write: null,
    forced_chatgpt_workspace_id: null,
    forced_login_method: null,
    web_search: null,
    tools: null,
    instructions: null,
    developer_instructions: null,
    compact_prompt: null,
    model_reasoning_effort: null,
    model_reasoning_summary: null,
    model_verbosity: null,
    service_tier: null,
    analytics: null,
    browser_use: null,
    computer_use: null,
    desktop: null,
    allow_login_shell: true,
    project_doc_max_bytes: 32768,
    project_doc_fallback_filenames: [],
    history: { persistence: "save-all", max_bytes: null },
    ...snapshot.config,
  } as Config;
  const result: ConfigReadResponse = {
    config,
    origins,
    layers: params.includeLayers ? layers : null,
  };
  return answer(result);
}

function edit(raw: unknown): ConfigEdit {
  const data = object(raw);
  const keyPath = string(data.keyPath, "keyPath");
  const mergeStrategy = data.mergeStrategy;
  if (
    (mergeStrategy !== "replace" && mergeStrategy !== "upsert") ||
    !Object.hasOwn(data, "value")
  )
    throw Error("expected a value and replace or upsert");
  return { keyPath, value: data.value as JsonValue, mergeStrategy };
}

function atPath(config: unknown, path: string[]) {
  for (const key of path) {
    if (!record(config) || !Object.hasOwn(config, key)) return;
    config = config[key];
  }
  return config as JsonValue | undefined;
}

function overridden({
  paths,
  flags,
  effective,
}: Commit): ConfigWriteResponse["overriddenMetadata"] {
  for (const path of paths) {
    if (atPath(flags.config, path) === undefined) continue;
    // A flag can override only one member of a table. Report the full
    // effective, redacted value from the same validated write transaction.
    const value = atPath(effective, path);
    if (value !== undefined)
      return {
        message: "Overridden by session flags",
        overridingLayer: {
          name: { type: "sessionFlags" },
          version: flags.version,
        },
        effectiveValue: value,
      };
  }
  return null;
}

const messages = {
  configLayerReadonly: "Only writes to the user config are allowed",
  configVersionConflict:
    "Configuration was modified since last read. Fetch latest version and retry.",
  configValidationError: "Invalid configuration. No edits were applied.",
};
export async function configuration(
  method: string,
  p: Dict,
  system: System,
  host: Host,
  sessions: Iterable<Session>,
  settings: Settings,
) {
  const init = host.args.init;
  if (method === "configRequirements/read")
    return answer({
      requirements: null,
      supportsIndependentSpeedModes: false,
    } satisfies ConfigRequirementsReadResponse);
  if (method === "config/read") {
    if (p.cwd != null && !isAbsolute(string(p.cwd)))
      throw Error("expected an absolute cwd");
    for (const option of [p.includeLayers, p.excludeOrigins])
      if (option != null && typeof option !== "boolean")
        throw Error("expected a boolean");
    return read(await system.call<Snapshot>("config/read", { init }), p);
  }
  const single = method === "config/value/write";
  if (!single && !Array.isArray(p.edits)) throw Error("expected edits");
  if (p.reloadUserConfig != null && typeof p.reloadUserConfig !== "boolean")
    throw Error("expected reloadUserConfig to be a boolean");
  const result = await system.call<Commit | { failure: keyof typeof messages }>(
    "config/batch",
    {
      init,
      edits: single ? [edit(p)] : (p.edits as unknown[]).map(edit),
      expectedVersion:
        p.expectedVersion == null ? null : string(p.expectedVersion),
      filePath: p.filePath == null ? null : string(p.filePath),
    },
  );
  if ("failure" in result)
    throw new RpcError(-32600, messages[result.failure], {
      config_write_error_code: result.failure,
    });
  const overriddenMetadata = overridden(result);
  const response: ConfigWriteResponse = {
    status: overriddenMetadata ? "okOverridden" : "ok",
    filePath: result.file,
    version: result.version,
    overriddenMetadata,
  };
  // An edit never silently replaces the transport, identity, startup
  // instructions or sandbox of a running thread.
  const active = [...sessions];
  if (result.paths.some((path) => path[0] === "hooks")) {
    settings.hookConfig = result.preview.hookConfig;
    for (const session of active)
      session.agent.state.settings.hookConfig = result.preview.hookConfig;
  }
  if (!single && p.reloadUserConfig) {
    const {
      skills,
      compact_prompt,
      review_model,
      project_doc_max_bytes,
      project_doc_fallback_filenames,
    } = result.preview;
    const changes = {
      skills,
      compact_prompt,
      review_model,
      project_doc_max_bytes,
      project_doc_fallback_filenames,
    };
    Object.assign(settings, changes);
    for (const session of active)
      Object.assign(session.agent.state.settings, changes);
    if (result.paths.some((path) => path[0] === "skills"))
      return answer(response, () => host.rpc.notify("skills/changed", {}));
  }
  return answer(response);
}
