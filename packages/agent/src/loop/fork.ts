// Port of Codex rust-v0.180.0 thread-store/src/local/paginated_fork.rs
// and core/src/thread_rollout_truncation.rs (Apache-2.0).
import { message, text } from "./context.ts";
import { userRow } from "./rollout.ts";
import { record, type Dict, type InputItem } from "../types.ts";

export type ForkBoundary = { mode: "before" | "through"; turnId: string };
export class InvalidFork extends Error {}

function event(row: Dict | undefined) {
  return row?.type === "event_msg" && record(row.payload)
    ? row.payload
    : undefined;
}

export function startOfTurn(rows: Dict[], turnId: string) {
  const index = rows.findIndex((row) => {
    const e = event(row);
    return e?.type === "task_started" && e.turn_id === turnId;
  });
  if (index < 1) throw new InvalidFork("turn not found: " + turnId);
  const shell = event(rows[index])?.user_shell_command;
  if (typeof shell === "string")
    return { index, cut: index, input: message("user", text("!" + shell)) };
  // Early CordiAct rollouts saved the input first. Paginated records put
  // it inside the turn, following any host-generated context envelopes.
  const previous = rows[index - 1];
  if (previous && !previous.metadata && userRow(previous))
    return { index, cut: index - 1, input: previous.payload as InputItem };
  for (const row of rows.slice(index + 1)) {
    const e = event(row);
    if (
      e &&
      ["task_started", "task_complete", "turn_aborted"].includes(String(e.type))
    )
      break;
    if (userRow(row))
      return { index, cut: index, input: row.payload as InputItem };
    if (
      e?.type === "item_completed" &&
      record(e.item) &&
      e.item.type === "CommandExecution" &&
      e.item.source === "user_shell" &&
      Array.isArray(e.item.command)
    )
      return {
        index,
        cut: index,
        input: message("user", text("!" + e.item.command.at(-1))),
      };
  }
  throw new InvalidFork("missing turn input boundary");
}

export function forkPrefix(rows: Dict[], { mode, turnId }: ForkBoundary) {
  const { index, cut } = startOfTurn(rows, turnId);
  if (mode === "before") return rows.slice(0, cut);
  for (let i = index + 1; i < rows.length; i++) {
    const e = event(rows[i]);
    if (!e) continue;
    if (e.type === "task_started") break;
    if (
      e.turn_id !== turnId ||
      (e.type !== "task_complete" && e.type !== "turn_aborted")
    )
      continue;
    // Preserve the editor's final view if it has been checkpointed. No
    // subsequent compaction, injection or input may enter this snapshot.
    const view = event(rows[i + 1]);
    const hasView =
      view?.type === "app_turn" && record(view.turn) && view.turn.id === turnId;
    return rows.slice(0, i + (hasView ? 2 : 1));
  }
  throw new InvalidFork(
    `lastTurnId '${turnId}' identifies an in-progress turn`,
  );
}
