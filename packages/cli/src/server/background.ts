// Adapted from OpenAI Codex rust-v0.180.0 app-server/src/
// request_processors/thread_processor.rs (Apache-2.0).
import {
  background,
  clean,
  terminate,
  type Agent,
  type Dict,
} from "@cordiact/agent";
import { RpcError } from "./connection.ts";

function parseId(value: unknown, name: string) {
  if (typeof value !== "string")
    throw new RpcError(-32602, name + " must be a string");
  const parsed = Number(value);
  if (
    !/^[+-]?[0-9]+$/.test(value) ||
    parsed < -2147483648 ||
    parsed > 2147483647
  )
    throw new RpcError(-32600, "invalid " + name);
  return parsed;
}

export async function terminals(
  agent: Pick<Agent, "state">,
  method: string,
  p: Dict,
) {
  const { state } = agent;
  if (method === "thread/backgroundTerminals/clean") {
    await clean(state);
    return {};
  }
  if (method === "thread/backgroundTerminals/terminate") {
    const id = parseId(p.processId, "background terminal process id");
    return { terminated: await terminate(state, id) };
  }
  const cursor = p.cursor == null ? -Infinity : parseId(p.cursor, "cursor");
  const limit = p.limit ?? 4294967295;
  if (
    typeof limit !== "number" ||
    !Number.isInteger(limit) ||
    limit < 0 ||
    limit > 4294967295
  )
    throw new RpcError(-32602, "limit must be an unsigned integer");
  const rows = (await background(state)).filter(
    (row) => Number(row.processId) > cursor,
  );
  const data = rows.slice(0, Math.max(1, limit));
  return {
    data,
    nextCursor: data.length < rows.length ? data.at(-1)!.processId : null,
  };
}
