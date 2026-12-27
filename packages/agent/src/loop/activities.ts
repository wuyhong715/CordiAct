// Presentation history for local turns. Keep command results that were
// visible in the UI, never a private response object or a raw patch.
import { record, type DisplayDetails, type Item } from "../types.ts";
import type { SavedTurn } from "./history.ts";

export function quote(value: string) {
  if (/^[a-zA-Z0-9_./:@%+=,-]+$/.test(value)) return value;
  if (!value.includes("'")) return "'" + value + "'";
  if (!/["$`\\]/.test(value)) return '"' + value + '"';
  return "'" + value.replaceAll("'", "'\\''") + "'";
}

export function activity(
  item: Item,
  sourceId?: string,
  details?: DisplayDetails,
): Item | undefined {
  const id = sourceId ?? item.id;
  const { type, status } = item;
  switch (type) {
    case "command_execution":
      return {
        type,
        id,
        status,
        command: item.command,
        argv: details?.argv,
        ...(item.userShell
          ? { userShell: item.userShell, durationMs: item.durationMs }
          : {}),
        aggregated_output: item.aggregated_output,
        exit_code: item.exit_code,
        cwd: details?.cwd,
        processId: details?.processId,
      };
    case "file_change":
      return {
        type,
        id,
        status,
        changes: Array.isArray(item.changes)
          ? item.changes
              .filter(record)
              .map(({ path, kind }) => ({ path, kind }))
          : [],
      };
    case "mcp_tool_call":
      return { type, id, status, server: item.server, tool: item.tool };
    case "collab_tool_call":
      return {
        type,
        id,
        status,
        tool: item.tool,
        sender_thread_id: item.sender_thread_id,
        receiver_thread_ids: item.receiver_thread_ids,
      };
    case "web_search":
      return { type, id, query: item.query, status: "completed" };
    case "todo_list":
      return { type, id, items: item.items };
  }
}

export function* timeline(turn: SavedTurn) {
  const entries = turn.activities ?? [];
  let index = 0;
  for (let pos = 0; pos <= turn.messages.length; pos++) {
    while (index < entries.length && entries[index]!.at === pos)
      yield { activity: entries[index++]!.item };
    if (pos < turn.messages.length) yield { message: turn.messages[pos]! };
  }
}
