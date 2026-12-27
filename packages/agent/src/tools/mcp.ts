// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/mcp_tool_call.rs,
// tools/handlers/mcp_resource.rs and codex-mcp (Apache-2.0).
import { callMcp } from "./elicitation.ts";
import { assets } from "../assets.ts";
import { text } from "../loop/context.ts";
import type { Turn } from "../turn.ts";
import {
  type McpServer,
  type McpApproval,
  type Content,
  type Dict,
  type ToolSpec,
  object,
  record,
  string,
  errorText,
} from "../types.ts";
import type { Definition, Invocation, Outcome } from "./router.ts";
import { truncate } from "./shell.ts";

function needsApproval(mode: McpApproval, hints: Dict) {
  if (mode === "prompt") return true;
  if (mode === "approve" || hints.readOnlyHint === true) return false;
  return (
    mode === "writes" ||
    hints.destructiveHint !== false ||
    hints.openWorldHint !== false
  );
}

// The transport never receives an unconfigured URL or command from a model.
// Never follow unbounded, circular pagination supplied by a server.
async function pageThrough(
  turn: Turn,
  server: string,
  method: string,
  key: string,
  signal: AbortSignal,
) {
  const found: Dict[] = [];
  let cursor: string | undefined;
  const seen = new Set<string>();
  do {
    const response = await turn.system.call<Dict>(
      method,
      { server, cursor },
      signal,
    );
    const items = response[key];
    if (!Array.isArray(items)) throw Error("invalid MCP list");
    found.push(...items.map(object));
    if (response.nextCursor == null) break;
    cursor = string(response.nextCursor);
    if (seen.has(cursor) || seen.size >= 128)
      throw Error("invalid MCP pagination");
    seen.add(cursor);
  } while (true);
  return found;
}

function contentParts(result: Dict, limit: number): Content[] {
  const parts: Content[] = [];
  let budget = limit;
  for (const entry of Array.isArray(result.content) ? result.content : []) {
    if (budget <= 0) break;
    const block = object(entry);
    if (
      block.type === "image" &&
      typeof block.mimeType === "string" &&
      /^image\/(png|jpeg|gif|webp)$/i.test(block.mimeType) &&
      typeof block.data === "string"
    ) {
      parts.push({
        type: "input_image",
        image_url: "data:" + block.mimeType + ";base64," + block.data,
      });
    } else {
      const value =
        block.type === "text" ? string(block.text) : JSON.stringify(block);
      parts.push(text(truncate(value, budget)));
      budget -= Math.ceil(Buffer.byteLength(value) / 4);
    }
  }
  if (!parts.length && result.structuredContent != null)
    parts.push(text(truncate(JSON.stringify(result.structuredContent), limit)));
  return parts;
}

async function tracked(
  turn: Turn,
  inv: Invocation,
  server: string,
  tool: string,
  args: Dict,
  fn: () => Promise<Dict>,
  resource = false,
  limit = 10000,
): Promise<Outcome> {
  if (turn.settings.memories?.disable_on_external_context)
    turn.history.excludeMemory();
  const item = {
    type: "mcp_tool_call",
    id: turn.next(),
    server,
    tool,
    arguments: args,
  };
  turn.item(
    "item.started",
    {
      ...item,
      status: "in_progress",
      error: null,
      result: null,
    },
    inv.callId,
  );
  const start = performance.now();
  try {
    const value = await fn();
    const body = resource ? JSON.stringify(value) : undefined;
    const result = resource
      ? { content: [{ type: "text", text: body }] }
      : value;
    const output =
      body !== undefined
        ? truncate(body, limit)
        : [
            text(
              `Wall time: ${Number(((performance.now() - start) / 1000).toFixed(4))} seconds\nOutput:`,
            ),
            ...contentParts(result, limit),
          ];
    turn.item(
      "item.completed",
      {
        ...item,
        status: result.isError ? "failed" : "completed",
        error: null,
        result: {
          content: result.content ?? [],
          structured_content: result.structuredContent ?? null,
        },
      },
      inv.callId,
    );
    return { output, value };
  } catch (e) {
    const message = inv.signal.aborted ? "interrupted" : errorText(e);
    turn.item(
      "item.completed",
      {
        ...item,
        status: "failed",
        result: null,
        error: { message },
      },
      inv.callId,
    );
    throw e;
  }
}

async function discover(turn: Turn, server: McpServer): Promise<Definition[]> {
  const items = await pageThrough(
    turn,
    server.name,
    "mcp/tools",
    "tools",
    turn.signal,
  );
  const out: Definition[] = [];
  const namespace = "mcp__" + server.name;
  const names = new Set<string>();
  for (const item of items) {
    const tool = string(item.name);
    if (
      (server.enabled_tools && !server.enabled_tools.includes(tool)) ||
      server.disabled_tools?.includes(tool)
    )
      continue;
    const name = tool.replace(/[^A-Za-z0-9_-]/g, "_");
    if (!name || names.has(name))
      throw Error("invalid or duplicate MCP tool name");
    names.add(name);
    const hints = record(item.annotations) ? item.annotations : {};
    const config =
      server.tools && Object.hasOwn(server.tools, tool)
        ? server.tools[tool]
        : undefined;
    const mode = config?.approval_mode ?? server.approval ?? "auto";
    const spec: ToolSpec = {
      type: "function",
      name: turn.code ? namespace + "__" + name : name,
      description: typeof item.description === "string" ? item.description : "",
      strict: false,
      parameters: object(item.inputSchema),
    };
    out.push({
      spec,
      namespace: turn.code ? undefined : namespace,
      deferred: !turn.code,
      parallel: server.parallel === true,
      run: async (input, inv) => {
        const args = object(input);
        return tracked(
          turn,
          inv,
          server.name,
          tool,
          args,
          async () => {
            if (
              needsApproval(mode, hints) &&
              !(await turn.approve(
                {
                  kind: "mcp",
                  sourceId: inv.callId,
                  title: server.name + " · " + tool,
                  detail: JSON.stringify(args, null, 2),
                  explanation: "调用外部 MCP 服务",
                  unsandboxed: true,
                },
                inv.signal,
              ))
            )
              throw Error("MCP tool call rejected by user");
            const interactive =
              turn.options.interactive &&
              turn.settings.approval !== "never" &&
              turn.ui.elicit;
            return callMcp(
              turn.system,
              server.name,
              tool,
              args,
              inv.signal,
              interactive
                ? {
                    threadId: turn.history.id,
                    turnId: turn.id,
                    elicit: interactive.bind(turn.ui),
                  }
                : undefined,
            );
          },
          false,
          config?.output_token_limit,
        );
      },
    });
  }
  return out;
}

function resources(turn: Turn, servers: McpServer[]): Definition[] {
  const byName = new Map(servers.map((s) => [s.name, s]));
  return assets.resources.map((spec) => ({
    spec,
    parallel: true,
    run: async (input, inv) => {
      const args = object(input);
      const tool = spec.name!;
      const server = args.server == null ? undefined : string(args.server);
      return tracked(
        turn,
        inv,
        server ?? "codex",
        tool,
        args,
        async () => {
          if (server !== undefined && !byName.has(server))
            throw Error("unknown MCP server " + server);
          if (tool === "read_mcp_resource") {
            if (!server) throw Error("missing MCP server");
            const uri = string(args.uri, "uri");
            const c = byName.get(server)!;
            if (
              c.approval === "prompt" &&
              !(await turn.approve(
                {
                  kind: "mcp",
                  sourceId: inv.callId,
                  title: server + " · " + tool,
                  detail: uri,
                  unsandboxed: true,
                },
                inv.signal,
              ))
            )
              throw Error("MCP resource read rejected by user");
            const value = await turn.system.call<Dict>(
              "mcp/read",
              { server, uri },
              inv.signal,
            );
            return { server, uri, contents: value.contents };
          }
          const templates = tool === "list_mcp_resource_templates";
          const key = templates ? "resourceTemplates" : "resources";
          const method = templates ? "mcp/templates" : "mcp/resources";
          if (server) {
            const cursor =
              args.cursor == null ? undefined : string(args.cursor);
            const value = await turn.system.call<Dict>(
              method,
              { server, cursor },
              inv.signal,
            );
            const rows = value[key];
            if (!Array.isArray(rows)) throw Error("invalid MCP list");
            return {
              server,
              [key]: rows.map((x) => ({ ...object(x), server })),
              nextCursor: value.nextCursor,
            };
          }
          if (args.cursor != null) throw Error("cursor requires a server");
          const pages = await Promise.all(
            servers.map(async (s) => {
              try {
                const rows = await pageThrough(
                  turn,
                  s.name,
                  method,
                  key,
                  inv.signal,
                );
                return rows.map((x) => ({ ...x, server: s.name }));
              } catch (e) {
                inv.signal.throwIfAborted();
                turn.ui.notice("MCP " + s.name + " · " + errorText(e));
                return [];
              }
            }),
          );
          return { [key]: pages.flat() };
        },
        true,
      );
    },
  }));
}

export async function mcpTools(turn: Turn): Promise<Definition[]> {
  const enabled = (turn.settings.mcp_servers ?? []).filter((s) => s.enabled);
  if (!enabled.length) return [];
  const groups = await Promise.all(
    enabled.map(async (s) => {
      try {
        return await discover(turn, s);
      } catch (e) {
        turn.signal.throwIfAborted();
        const reason = "MCP " + s.name + " · " + errorText(e);
        if (s.required) throw Error(reason);
        turn.ui.notice(reason);
        return [];
      }
    }),
  );
  return [...resources(turn, enabled), ...groups.flat()];
}
