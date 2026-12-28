import { describe, expect, it } from "vitest";
import {
  resolveEffectiveSettings,
  settingsPrecedence,
  type Settings,
} from "../src/index.ts";

const base = {
  root: "/repo",
  home: "/home/user",
  trusted: true,
  model: "gpt-6.3-astra",
  provider: "openai",
  effort: "high",
  verbosity: "medium",
  personality: null,
  reasoning_summary: "auto",
  web_search: "disabled",
  shell: "/bin/bash",
  sandbox: "workspace-write",
  approval: "on-request",
  instructions: null,
  compact_prompt: null,
  model_context_window: null,
  model_auto_compact_token_limit: null,
  project_doc_max_bytes: 32768,
  project_doc_fallback_filenames: [],
  stream_retries: 2,
  websockets: false,
  features: { goals: true, memories: false },
  history: null,
  mcp_servers: [],
} as Settings;

describe("effective settings", () => {
  it("documents the Codex-compatible precedence order", () => {
    expect(settingsPrecedence).toEqual([
      "defaults",
      "user",
      "project",
      "profile",
      "bundle",
      "cli",
      "thread",
      "turn",
    ]);
  });

  it("merges nested settings without mutating lower layers", () => {
    const result = resolveEffectiveSettings({
      defaults: base,
      user: { features: { memories: true }, model: "user-model" },
      cli: { features: { goals: false } },
      turn: { model: "turn-model" },
    });
    expect(result.model).toBe("turn-model");
    expect(result.features).toEqual({ goals: false, memories: true });
    expect(base.model).toBe("gpt-6.3-astra");
    expect(base.features).toEqual({ goals: true, memories: false });
  });

  it("replaces arrays at the higher layer", () => {
    const result = resolveEffectiveSettings({
      defaults: base,
      project: {
        mcp_servers: [
          { name: "local", transport: "stdio", required: false, enabled: true },
        ],
      },
    });
    expect(result.mcp_servers).toEqual([
      { name: "local", transport: "stdio", required: false, enabled: true },
    ]);
  });
});
