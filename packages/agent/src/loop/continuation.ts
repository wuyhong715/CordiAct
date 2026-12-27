// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/client.rs
// (Apache-2.0). The agent decides whether two model contexts are identical.
// Rust also checks that the original authenticated socket is still alive.
import { hash } from "node:crypto";
import type { Dict, InputItem } from "../types.ts";

interface Baseline {
  id: string;
  properties: string;
  context: { id: unknown; value: string }[];
  items: string[];
}
const cursors = new WeakMap<object, Baseline>();
const digest = (value: unknown) => hash("sha256", JSON.stringify(value));
export function forgetResponse(owner: object) {
  cursors.delete(owner);
}

// The transport always receives the full request so that an evicted socket
// can reconnect without asking for history. Only the wire input is trimmed.
export function websocketFrame(
  owner: object,
  request: Dict & { input: Dict[] },
  contextLength: number,
) {
  const previous = cursors.get(owner);
  // Consume once. A failed or cancelled attempt must not advance the cursor.
  forgetResponse(owner);
  const {
    input,
    client_metadata,
    stream_options,
    access_programs,
    request_country,
    ...stable
  } = request;
  const properties = digest(stable);
  const context = input.slice(0, contextLength).map((entry, index) => {
    // The original loop retains the initial context. Our plugin re-reads
    // it on every turn. Reuse only generated IDs for byte-identical entries.
    const value = digest({ ...entry, id: undefined });
    const prior = previous?.context[index];
    if (prior?.value === value && typeof prior.id === "string")
      input[index] = { ...entry, id: prior.id };
    return { id: input[index]?.id, value };
  });
  // Store digests of the sent snapshot, not live objects which can be
  // amended later by a tool or plugin. Never elide changed tool results.
  const items = input.map(digest);
  const continuation =
    previous &&
    previous.properties === properties &&
    previous.context.length === contextLength &&
    previous.items.length <= items.length &&
    previous.items.every((value, i) => value === items[i])
      ? { response_id: previous.id, offset: previous.items.length }
      : undefined;
  return {
    params: { request, continuation },
    completed(id: string, output: InputItem[]) {
      if (id)
        cursors.set(owner, {
          id,
          properties,
          context,
          items: [...items, ...output.map(digest)],
        });
    },
  };
}
