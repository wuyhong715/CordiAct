// Port of OpenAI Codex rust-v0.180.0 app-server/src/request_processors/
// thread_processor.rs and turn_processor.rs. Child lifetimes follow the root.
import { randomUUIDv7 } from "node:crypto";
import { string, type Dict, type Agent } from "@cordiact/agent";
import { ThreadUI } from "./interaction.ts";
import { answer, RpcError } from "./connection.ts";
import { inputItems, type Session } from "./session.ts";
import { started, turn } from "./protocol.ts";

type Member = Agent["state"]["group"]["members"][number];
export type Child = { member: Member; ui: ThreadUI };
export function children(sessions: Iterable<Session>) {
  const rows = new Map<string, Child>();
  for (const session of sessions) {
    for (const member of session.agent.state.group.members) {
      const ui = member.state.interaction;
      if (ui instanceof ThreadUI && member.status !== "shutdown")
        rows.set(member.id, { member, ui });
    }
  }
  return rows;
}
function supported(p: Dict, allowed: string[]) {
  const key = Object.keys(p).find(
    (k) => k !== "threadId" && p[k] != null && !allowed.includes(k),
  );
  if (key)
    throw new RpcError(
      -32600,
      "cannot change a child thread's " + key + " directly",
    );
}
export function resumeChild({ ui }: Child, p: Dict) {
  supported(p, ["excludeTurns", "persistExtendedHistory"]);
  return answer({
    ...started(ui.agent, ui.describe(!p.excludeTurns)),
    collaborationMode: null,
    turnsBackwardsCursor: null,
    itemsBackwardsCursor: null,
    itemsRevision: null,
  });
}

export function childAction({ ui, member }: Child, method: string, p: Dict) {
  if (member.state.options.agentVersion === "v2")
    throw new RpcError(
      -32600,
      "direct app-server input is not allowed for multi-agent v2 sub-agents",
    );
  if (method === "turn/interrupt") {
    if (!ui.active || ui.active.id !== p.turnId)
      throw new RpcError(-32600, "turn id does not match an active turn");
    const controller = member.controller;
    return answer({}, () => controller?.abort());
  }
  if (method !== "turn/start" && method !== "turn/steer")
    throw new RpcError(-32600, "operation unavailable for child threads");
  const value = inputItems(p.input)
    .map((item) => {
      if (item.type !== "text")
        throw new RpcError(-32602, "expected text for a child turn");
      return item.text;
    })
    .join("\n");
  if (!value.trim()) throw new RpcError(-32602, "empty input");
  if (method === "turn/steer") {
    supported(p, ["input", "expectedTurnId"]);
    if (!ui.active || ui.active.id !== p.expectedTurnId)
      throw new RpcError(-32600, "turn id does not match an active turn");
    ui.steer(value);
    return answer({ turnId: ui.active.id });
  }
  supported(p, ["input", "clientTurnId"]);
  if (ui.active || member.run)
    throw new RpcError(-32600, "thread already has an active turn");
  const current = turn(
    randomUUIDv7(),
    p.clientTurnId == null ? null : string(p.clientTurnId),
  );
  ui.active = current;
  return answer({ turn: current }, () => {
    try {
      member.state.group.direct(member.id, value, current.id);
    } catch (error) {
      ui.finish(error instanceof Error ? error.message : String(error));
    }
  });
}
