// Adapted from Codex rust-v0.180.0 codex-mcp/src/client_tool_catalog.rs
// and connection_manager/tool_catalog.rs (Apache-2.0).
import type { Tool } from "@codex-protocol/Tool";
import type { JsonValue } from "@codex-protocol/serde_json/JsonValue";
import type { Requests } from "../system.ts";
import { object, string, type Dict, type McpServer } from "../types.ts";

// Requests go only to configured servers. Bound circular or endless pagination.
export async function mcpPages<T extends Dict = Dict>(
  system: Requests,
  server: string,
  method: string,
  key: string,
  signal: AbortSignal,
  onMeta?: (value: JsonValue | null) => void,
) {
  const found: T[] = [];
  let cursor: string | undefined;
  const seen = new Set<string>();
  do {
    const response = await system.call<Dict>(
      method,
      { server, cursor },
      signal,
    );
    if (cursor === undefined) onMeta?.((response._meta ?? null) as JsonValue);
    const items = response[key];
    if (!Array.isArray(items)) throw Error("invalid MCP list");
    if (found.length + items.length > 10000)
      throw Error("MCP list exceeds 10000 entries");
    for (const item of items) found.push(object(item) as T);
    if (response.nextCursor == null) break;
    cursor = string(response.nextCursor);
    if (seen.has(cursor) || seen.size >= 128)
      throw Error("invalid MCP pagination");
    seen.add(cursor);
  } while (true);
  return found;
}

export function mcpAllowed(server: McpServer, tool: string) {
  return (
    server.enabled &&
    (!server.enabled_tools || server.enabled_tools.includes(tool)) &&
    !server.disabled_tools?.includes(tool)
  );
}

async function load(system: Requests, server: McpServer, signal: AbortSignal) {
  let meta: JsonValue | null = null;
  const tools = await mcpPages<Tool>(
    system,
    server.name,
    "mcp/tools",
    "tools",
    signal,
    (value) => {
      meta = value;
    },
  );
  return {
    meta: meta as JsonValue | null,
    tools: tools.filter((tool) => mcpAllowed(server, string(tool.name))),
  };
}
type Catalog = ReturnType<typeof load>;
// Only a thread-scoped startup may populate the shared catalog. Interrupting
// a turn must not cancel discovery for another editor request on this thread.
const catalogs = new WeakMap<Requests, Map<string, Catalog>>();
export async function mcpCatalog(
  system: Requests,
  server: McpServer,
  signal: AbortSignal,
  start = false,
): Catalog {
  const group = catalogs.get(system) ?? new Map<string, Catalog>();
  const cached = group.get(server.name);
  if (cached) {
    signal.throwIfAborted();
    const stop = Promise.withResolvers<never>();
    const cancel = () => stop.reject(signal.reason);
    signal.addEventListener("abort", cancel, { once: true });
    try {
      return await Promise.race([cached, stop.promise]);
    } finally {
      signal.removeEventListener("abort", cancel);
    }
  }
  const result = load(system, server, signal);
  if (start) {
    catalogs.set(system, group);
    group.set(server.name, result);
    void result.catch(() => group.delete(server.name));
  }
  return result;
}
