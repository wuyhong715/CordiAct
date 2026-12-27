// Adapted from Codex rust-v0.180.0 tui/src/temporary_structured_request.rs
// (Apache-2.0). Only the active provider, model and transport are shared.
import { Plugins } from "../plugins.ts";
import { Turn } from "../turn.ts";
import { AgentGroup } from "../tools/agents.ts";
import { Router } from "../tools/router.ts";
import { textOf, type Dict, type Settings } from "../types.ts";
import { baseInstructions } from "./collaboration.ts";
import { message, text } from "./context.ts";
import { History } from "./history.ts";

export async function structuredReply(
  parent: Turn,
  input: string,
  schema: Dict,
) {
  parent.signal.throwIfAborted();
  const settings: Settings = {
    ...parent.settings,
    trusted: false,
    approval: "never",
    reviewer: "user",
    sandbox: "read-only",
    permissions: undefined,
    instructions: null,
    features: {},
    mcp_servers: [],
    memories: null,
    update_plan: false,
    web_search: "disabled",
  };
  const deadline = AbortSignal.timeout(30000);
  const signal = AbortSignal.any([parent.signal, deadline]);
  const model = parent.options.model;
  const history = await History.create(parent.system, settings, model, true);
  const plugins = new Plugins();
  try {
    const turn = new Turn(
      {
        settings,
        system: parent.system,
        history,
        plugins,
        options: {
          model,
          schema,
          ephemeral: true,
          interactive: false,
          isolated: true,
          noEnvironment: true,
          subagents: false,
          structured: true,
        },
        group: new AgentGroup(history.id),
        path: "/root",
        storage: new Map(),
        grants: [],
        processes: new Map(),
        installation: parent.state.installation,
        nextItem: () => {
          throw Error("no tools in an isolated request");
        },
        interaction: {
          event() {},
          delta() {},
          notice() {},
          async approve() {
            return false;
          },
          async ask() {
            return undefined;
          },
        },
      },
      signal,
    );
    turn.context = [
      message(
        "developer",
        text(baseInstructions(settings, turn.options, turn.model)),
      ),
    ];
    turn.router = new Router(turn, []);
    // Sample once. Never dispatch even if the provider ignores the schema.
    const { items } = await parent.state.plugins.get("sample")(turn, [
      message("user", text(input)),
    ]);
    signal.throwIfAborted();
    let response: string | undefined;
    for (const item of items) {
      if (item.type === "reasoning") continue;
      if (item.type !== "message" || item.role !== "assistant")
        throw Error("临时请求返回了不允许的操作");
      response = textOf(item);
      if (Buffer.byteLength(response) > 8192) throw Error("临时请求的回复过长");
    }
    if (!response) throw Error("临时请求未返回答复");
    return response;
  } catch (e) {
    if (deadline.aborted) throw Error("临时请求超时");
    throw e;
  } finally {
    await history.close();
    await plugins.close();
  }
}
