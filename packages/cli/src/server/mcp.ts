// Port of Codex rust-v0.180.0 app-server/src/request_processors/mcp_processor.rs
// and mcp_server_status notifications (Apache-2.0).
import { effectiveMcp } from "@cordiact/agent";
import { randomUUIDv7 } from "node:crypto";
import type { Authorization } from "../mcp-login.ts";
import type { McpServerOauthLoginCompletedNotification } from "@codex-v2/McpServerOauthLoginCompletedNotification";
import {
  callMcp,
  mcpCatalog,
  mcpAllowed,
  mcpPages,
  object,
  record,
  integer,
  string,
  type System,
  type Agent,
  type Settings,
  type McpServer,
  type Dict,
} from "@cordiact/agent";
import type { Resource } from "@codex-protocol/Resource";
import type { ResourceTemplate } from "@codex-protocol/ResourceTemplate";
import type { McpServerStatus as Status } from "@codex-v2/McpServerStatus";
import type { McpServerStatusUpdatedNotification as Startup } from "@codex-v2/McpServerStatusUpdatedNotification";
import type { ListMcpServerStatusResponse } from "@codex-v2/ListMcpServerStatusResponse";
import type { McpResourceReadResponse } from "@codex-v2/McpResourceReadResponse";
import { answer, RpcError, type Connection } from "./connection.ts";

function metadata(p: Dict, resource: boolean) {
  if (p._meta == null) return {};
  const meta = object(p._meta);
  for (const key of [
    "x-codex-turn-metadata",
    "codex/connectionLease",
    "codex/sandbox-launcher",
    ...(resource ? ["threadId"] : []),
    ...(p.server === "codex_apps"
      ? ["connector_id", "link_id", "_codex_apps"]
      : []),
  ])
    if (Object.hasOwn(meta, key))
      throw new RpcError(-32600, "reserved MCP metadata key " + key);
  return meta;
}

export class McpEditor {
  readonly #cancel = new AbortController();
  constructor(
    private readonly system: System,
    private readonly settings: Settings,
    private readonly rpc: Connection,
    private readonly agent?: Agent,
  ) {}
  get servers() {
    return this.agent?.state.options.isolated
      ? []
      : effectiveMcp(this.settings);
  }
  get signal() {
    return this.#cancel.signal;
  }
  close() {
    this.#cancel.abort();
  }

  start() {
    const threadId = this.agent?.id;
    if (!threadId) return;
    for (const server of this.servers) {
      if (!server.enabled) continue;
      const begin = performance.now();
      const report = (status: Startup["status"]) => {
        if (this.signal.aborted) return;
        this.rpc.notify("mcpServer/startupStatus/updated", {
          threadId,
          name: server.name,
          environmentId: null,
          status,
          durationMs:
            status === "starting"
              ? null
              : Math.round(performance.now() - begin),
          error: status === "failed" ? "MCP startup failed" : null,
          failureReason: null,
        } satisfies Startup);
      };
      report("starting");
      void mcpCatalog(this.system, server, this.signal, true).then(
        () => report("ready"),
        () => report("failed"),
      );
    }
  }

  async #status(
    server: McpServer,
    full: boolean,
    connector?: string,
  ): Promise<Status> {
    const name = server.name;
    const row: Status = {
      name,
      environmentId: null,
      runtimeStatus: this.agent ? "disabled" : null,
      pluginId: null,
      httpOrigin: null,
      httpUrl: null,
      serverInfo: null,
      serverCapabilities: null,
      toolListMeta: null,
      tools: {},
      toolsError: null,
      resources: [],
      resourceTemplates: [],
      authStatus: server.transport === "stdio" ? "unsupported" : "unknown",
    };
    if (!server.enabled) return row;
    try {
      const info = await this.system.call<
        Pick<
          Status,
          "serverInfo" | "serverCapabilities" | "httpOrigin" | "authStatus"
        >
      >("mcp/info", { server: name }, this.signal);
      const identity = info.serverInfo;
      row.serverInfo = {
        name: identity?.name ?? name,
        title: identity?.title ?? null,
        version: identity?.version ?? "",
        description: identity?.description ?? null,
        websiteUrl: identity?.websiteUrl ?? null,
        icons: identity?.icons ?? null,
      };
      row.serverCapabilities = info.serverCapabilities;
      row.authStatus = info.authStatus;
      row.httpOrigin = info.httpOrigin;
      const catalog = await mcpCatalog(this.system, server, this.signal);
      row.toolListMeta = catalog.meta;
      row.tools = Object.fromEntries(
        catalog.tools
          .filter(
            (t) =>
              connector === undefined ||
              (record(t._meta) &&
                (t._meta.connector_id === connector ||
                  t._meta.connectorId === connector)),
          )
          .map((t) => [t.name, t]),
      );
      if (this.agent) row.runtimeStatus = "connected";
      if (
        full &&
        record(info.serverCapabilities) &&
        info.serverCapabilities.resources
      ) {
        [row.resources, row.resourceTemplates] = await Promise.all([
          mcpPages<Resource>(
            this.system,
            name,
            "mcp/resources",
            "resources",
            this.signal,
          ).catch(() => []),
          mcpPages<ResourceTemplate>(
            this.system,
            name,
            "mcp/templates",
            "resourceTemplates",
            this.signal,
          ).catch(() => []),
        ]);
      }
    } catch {
      if (this.agent) row.runtimeStatus = "failed";
      row.toolsError = "MCP tool discovery failed";
    }
    if (
      server.transport === "streamable_http" &&
      row.authStatus === "unknown"
    ) {
      const state = await this.system
        .call<Pick<Status, "authStatus">>(
          "mcp/authStatus",
          { server: name },
          this.signal,
        )
        .catch(() => undefined);
      if (state) row.authStatus = state.authStatus;
    }
    this.signal.throwIfAborted();
    return row;
  }

  #list(p: Dict) {
    const name = p.serverName == null ? undefined : string(p.serverName);
    const connector = p.connectorId == null ? undefined : string(p.connectorId);
    const detail = string(p.detail ?? "full");
    if (detail !== "full" && detail !== "toolsAndAuthOnly")
      throw Error("invalid MCP status detail");
    if (p.environmentId != null && (!this.agent || !name))
      throw new RpcError(
        -32600,
        "environmentId requires serverName and threadId",
      );
    // User registrations are unscoped, even for locally launched servers.
    const servers = this.servers.filter(
      (s) => p.environmentId == null && (name === undefined || s.name === name),
    );
    const token = string(p.cursor ?? "0");
    const offset = Number(token);
    if (
      !/^\d+$/.test(token) ||
      !Number.isSafeInteger(offset) ||
      offset > servers.length
    )
      throw new RpcError(-32600, "invalid MCP cursor");
    const end = offset + Math.max(1, integer(p.limit, servers.length));
    // Page before connecting. A partial list must not launch unrelated servers.
    const rows = servers.slice(offset, end);
    return answer(
      Promise.all(
        rows.map((s) => this.#status(s, detail === "full", connector)),
      ).then(
        (data) =>
          ({
            data,
            nextCursor: end < servers.length ? String(end) : null,
          }) satisfies ListMcpServerStatusResponse,
      ),
    );
  }

  #authorize(p: Dict) {
    const name = string(p.name);
    const server = this.servers.find((s) => s.name === name);
    if (
      !server?.enabled ||
      server.transport !== "streamable_http" ||
      p.environmentId != null
    )
      throw new RpcError(
        -32600,
        "OAuth requires an enabled streamable HTTP server",
      );
    const registration = string(p.clientRegistration ?? "auto");
    if (!["cimd", "dcr", "auto"].includes(registration))
      throw Error("invalid clientRegistration");
    if (
      p.scopes != null &&
      (!Array.isArray(p.scopes) || p.scopes.some((s) => typeof s !== "string"))
    )
      throw Error("invalid scopes");
    const timeoutSecs = integer(p.timeoutSecs, 300, 1, 3600);
    const loginId = randomUUIDv7();
    const started = Promise.withResolvers<{
      authorizationUrl: string;
      loginId: string;
    }>();
    let issued = false;
    const complete = (success: boolean) => {
      if (this.signal.aborted) return;
      if (!issued) {
        started.reject(
          new RpcError(-32603, "could not initialize MCP authorization"),
        );
        return;
      }
      this.rpc.notify("mcpServer/oauthLogin/completed", {
        name,
        threadId: this.agent?.id ?? null,
        loginId,
        success,
        error: success ? undefined : "MCP authorization did not complete",
      } satisfies McpServerOauthLoginCompletedNotification);
    };
    void this.system
      .call<unknown, Authorization>(
        "mcp/login",
        { server: name, registration, scopes: p.scopes, timeoutSecs },
        this.signal,
        ({ authorizationUrl }) => {
          issued = true;
          started.resolve({ authorizationUrl, loginId });
        },
      )
      .then(
        () => complete(true),
        () => complete(false),
      );
    return answer(started.promise);
  }
  handle(method: string, p: Dict) {
    if (method === "mcpServer/oauth/login") return this.#authorize(p);
    if (method === "mcpServerStatus/list") return this.#list(p);
    const name = string(p.server, "server");
    const server = this.servers.find((s) => s.name === name);
    if (!server?.enabled || p.environmentId != null)
      throw new RpcError(-32603, "unknown or disabled MCP server");
    if (method === "mcpServer/resource/read") {
      if (p.target != null || p.originCallId != null || p.connectorId != null)
        throw new RpcError(-32600, "hosted app resources are not supported");
      const meta = metadata(p, true);
      const uri = string(p.uri, "uri");
      return answer(
        this.system
          .call<Pick<McpResourceReadResponse, "contents">>(
            "mcp/read",
            {
              server: name,
              uri,
              meta: Object.keys(meta).length ? meta : undefined,
            },
            this.signal,
          )
          .then(
            ({ contents }) =>
              ({
                contents,
                originCallId: null,
              }) satisfies McpResourceReadResponse,
          ),
      );
    }
    const agent = this.agent;
    if (!agent) throw new RpcError(-32602, "a loaded thread is required");
    const tool = string(p.tool, "tool");
    if (!mcpAllowed(server, tool))
      throw new RpcError(-32603, "disabled MCP tool");
    const args = object(p.arguments ?? {});
    const threadId = agent.id;
    const meta = { ...metadata(p, false), threadId };
    // This is an explicit action by a trusted editor. It is not model output.
    // A separate server prompt still requires the user and a live thread.
    const prompt =
      this.settings.approval === "never"
        ? undefined
        : {
            threadId,
            turnId: null,
            elicit: (request: Dict, signal: AbortSignal) =>
              this.rpc.request(
                "mcpServer/elicitation/request",
                request,
                signal,
              ),
          };
    return answer(
      callMcp(this.system, name, tool, args, this.signal, prompt, meta),
    );
  }
}
