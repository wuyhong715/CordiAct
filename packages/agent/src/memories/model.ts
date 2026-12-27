// Adapted from OpenAI Codex 0.180.0, memories/write/src/{phase1,phase2}.rs.
// Both worker conversations are ephemeral. The consolidation worker may only
// see the supplied virtual workspace, with no shell, network tools or plugins.
import { randomUUIDv7 } from "node:crypto";
import { prompt } from "../assets.ts";
import { message, text } from "../loop/context.ts";
import { History } from "../loop/history.ts";
import { sample } from "../loop/model.ts";
import { Plugins } from "../plugins.ts";
import { AgentGroup } from "../tools/agents.ts";
import { codeTools } from "../tools/code.ts";
import { Router } from "../tools/router.ts";
import { Turn, type SessionState } from "../turn.ts";
import { isCall, textOf, type Dict, type Settings } from "../types.ts";
import { consolidationTools, fragments } from "./tools.ts";
import type { Files, Workspace } from "./store.ts";

export function render(template: string, values: Record<string, string>) {
  return template.replace(/\{\{\s*(\w+)\s*\}\}/g, (_, key: string) => {
    if (!Object.hasOwn(values, key))
      throw Error("unknown memory placeholder " + key);
    return values[key]!;
  });
}
export function template(w: Workspace, name: string) {
  return prompt("memories/" + name + (w.config.version === "v2" ? "_v2" : ""));
}
export interface Pipeline {
  state: SessionState;
  workspace: Workspace;
  scope: string;
  chatgpt: boolean;
  signal: AbortSignal;
}

export function selectModel(p: Pipeline, extract: boolean) {
  const c = p.workspace.config;
  const configured = extract ? c.extract_model : c.consolidation_model;
  return (
    configured?.trim() ||
    (p.chatgpt
      ? extract
        ? "gpt-6-luna"
        : "gpt-6.1-terra"
      : p.state.options.model)
  );
}

export async function worker(
  p: Pipeline,
  system: string,
  input: string,
  task: { files: Files; written: Set<string> } | { schema: Dict },
) {
  p.signal.throwIfAborted();
  const { state, workspace: w } = p;
  const extract = "schema" in task;
  const model = selectModel(p, extract);
  const settings: Settings = {
    ...state.settings,
    reviewer: "user",
    approval: "never",
    sandbox: "read-only",
    permissions: undefined,
    features: null,
    memories: null,
    mcp_servers: null,
    instructions: null,
    reasoning_summary: null,
    web_search: "disabled",
    websockets: false,
  };
  const signal = AbortSignal.any([
    p.signal,
    AbortSignal.timeout(extract ? 90_000 : 180_000),
  ]);
  const history = await History.create(state.system, settings, model, true);
  const plugins = new Plugins();
  const turn = new Turn(
    {
      system: state.system,
      settings,
      history,
      plugins,
      installation: state.installation,
      options: {
        model,
        interactive: false,
        ephemeral: true,
        subagents: false,
        search: "disabled",
        memoryFor: extract ? "extraction" : "consolidation",
        ...(extract
          ? { effort: "low", schema: task.schema }
          : { serviceTier: w.config.consolidation_service_tier }),
      },
      group: new AgentGroup(history.id),
      path: "/memory",
      processes: new Map(),
      storage: new Map(),
      grants: [],
      nextItem: () => randomUUIDv7(),
      interaction: {
        event() {},
        delta() {},
        notice() {},
        approve: async () => false,
        ask: async () => undefined,
      },
    },
    signal,
  );
  try {
    turn.context = [message("developer", text(system))];
    if (extract && w.config.version === "v2") {
      for (const part of fragments(input))
        history.items.push(message("user", text(part)));
    } else history.items.push(message("user", text(input)));
    const cells = codeTools(turn);
    turn.router = new Router(
      turn,
      extract
        ? []
        : [
            ...cells.filter(
              (d) =>
                d.namespace === "functions" &&
                ["exec", "wait"].includes(d.spec.name!),
            ),
            ...consolidationTools(turn, w, task.files, task.written),
          ],
    );
    for (let step = 0; step < 24; step++) {
      const { items, complete } = await sample(turn, history.items);
      signal.throwIfAborted();
      const calls = items.filter(isCall);
      if (calls.length) {
        if (extract) throw Error("memory extraction attempted a tool");
        history.items.push(...items, ...(await turn.router.dispatch(calls)));
        continue;
      }
      const finals = items.filter(
        (i) =>
          i.type === "message" &&
          i.role === "assistant" &&
          i.phase !== "commentary",
      );
      if (finals.length !== 1 || complete.end_turn === false)
        throw Error("memory response incomplete");
      return textOf(finals[0]!).trim();
    }
    throw Error("memory worker reached its step limit");
  } finally {
    await turn.router?.close();
    await plugins.close();
    await history.close();
  }
}
