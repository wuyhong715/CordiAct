// Port of Codex rust-v0.180.0 tui/src/app_server_session.rs and
// context-fragments/src/side_conversation.rs (Apache-2.0).
import { prompt } from "../assets.ts";
import type { SessionState } from "../turn.ts";
import { message, text } from "./context.ts";
import type { History } from "./history.ts";

export function temporarySide(parent: SessionState) {
  const policy = prompt("side/policy");
  const existing = parent.settings.instructions;
  return {
    settings: {
      ...parent.settings,
      instructions: existing?.trim() ? existing + "\n\n" + policy : policy,
      features: {
        ...parent.settings.features,
        goals: false,
        multi_agent: false,
        memories: false,
      },
      memories: null,
    },
    options: {
      ...parent.options,
      side: true,
      ephemeral: true,
      subagents: false,
      planMode: false,
      collaborationInstructions: undefined,
      schema: undefined,
    },
    async seed(history: History) {
      history.inherit(parent.history, true);
      const items = [
        message(
          "developer",
          text("<side_conversation>" + policy + "</side_conversation>"),
        ),
        message("user", text(prompt("side/boundary"))),
      ];
      // The delimiter is model input, never a user turn or an exportable
      // question. Keep it through compaction while the side thread is open.
      history.markContext(items);
      await history.inject(
        items.map((item) => ({ item, retention: "alwaysInThread" })),
      );
    },
  };
}
