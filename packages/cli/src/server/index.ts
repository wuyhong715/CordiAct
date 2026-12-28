// OpenAI Codex rust-v0.181.0-alpha.32 app-server/src/message_processor.rs and v2
// protocol adapted to the CordiAct TypeScript runtime (Apache-2.0).
import { realpath } from "node:fs/promises";
import { isAbsolute } from "node:path";
import {
  Catalog,
  ensureModels,
  Receipts,
  eligibleThread,
  hookList,
  collaborationModes,
  injections,
  projectPath,
  skills,
  readTranscript,
  appHome,
  assets,
  object,
  record,
  errorText,
  string,
  System,
  listSessions,
  moveSession,
  deleteSession,
  History,
  type Dict,
  type Settings,
  type Resume,
} from "@cordiact/agent";
import { Queue } from "./queue.ts";
import { Channel, SessionPool } from "./subscriptions.ts";
import { Searches } from "../search.ts";
import { featurePage } from "../features.ts";
import { childAction, children, resumeChild } from "./children.ts";
import { terminals } from "./background.ts";
import { Accounts } from "./accounts.ts";
import { configuration } from "./configuration.ts";
import { prepareApprovedPlan } from "./approved-plan.ts";
import { McpEditor } from "./mcp.ts";
import { Commands } from "../command.ts";
import type { Args } from "../args.ts";
import { answer, Connection, RpcError, type Wire } from "./connection.ts";
import { listen } from "./listener.ts";
import { localSocket, proxy } from "./wire.ts";
import { pluginRequest } from "./plugins.ts";
import { profileRequest } from "./profiles.ts";
import type { ThreadEventPage } from "./event-stream.ts";
import { websocketOptions } from "../executor.ts";
import {
  describe,
  models,
  page,
  replay,
  itemPage,
  turnPage,
} from "./protocol.ts";
import { type Host, Session } from "./session.ts";

function eventStreamPage(session: Session, params: Dict) {
  if (params.eventCursor == null && params.includeEventStream !== true)
    return undefined;
  return session.events.page(params.eventCursor, params.eventLimit);
}

class Server {
  readonly host: Host;
  readonly receipts: Receipts;
  readonly commands = new Commands();
  readonly queue: Queue;
  readonly mcp: McpEditor;
  readonly accounts: Accounts;
  readonly searches: Searches;
  readonly sessions: Map<string, Session>;
  readonly system: System;
  readonly settings: Settings;
  #initialized = false;
  constructor(
    host: Host,
    system: System,
    c: Settings,
    readonly pool?: SessionPool,
  ) {
    this.host = host;
    this.receipts = new Receipts(host.home);
    this.sessions = pool?.sessions ?? new Map<string, Session>();
    this.queue = new Queue(
      host.home,
      host.rpc,
      this.sessions,
      pool?.pendingQueue,
    );
    this.mcp = new McpEditor(system, c, host.rpc);
    this.system = system;
    this.settings = c;
    this.searches = new Searches(system, host.rpc);
    this.accounts = new Accounts(
      system,
      host.rpc,
      c.provider === "openai",
      async () => {
        // A socket, pending approval or memory workspace must never be reused
        // by a new account. Close only threads using managed OpenAI auth.
        for (const session of this.sessions.values()) {
          if (session.agent.state.settings.provider !== "openai") continue;
          await session.close();
          this.sessions.delete(session.id);
          this.broadcast("thread/closed", { threadId: session.id });
        }
      },
    );
  }
  broadcast(method: string, p: unknown) {
    if (this.pool) this.pool.broadcast(method, p);
    else this.host.rpc.notify(method, p);
  }
  async #summary(p: Dict) {
    const all = await listSessions(
      this.settings,
      10000,
      "",
      true,
      p.archived === true,
    );
    const result = new Map(
      all.map((s) => [
        s.id,
        describe(this.settings, s, s.path, null, [], { type: "notLoaded" }),
      ]),
    );
    for (const s of this.sessions.values())
      if (!s.ephemeral && p.archived !== true)
        result.set(s.id, s.ui.describe(false));
    let rows = [...result.values()];
    if (Array.isArray(p.sourceKinds) && p.sourceKinds.length) {
      const sources = p.sourceKinds;
      rows = rows.filter((s) => sources.includes(s.source));
      if (
        p.archived !== true &&
        (sources.includes("subAgent") ||
          sources.includes("subAgentThreadSpawn"))
      ) {
        for (const { member, ui } of children(this.sessions.values()).values())
          if (member.state.options.agentVersion === "v1")
            rows.push(ui.describe(false));
      }
    } else rows = rows.filter((s) => s.source !== "exec");
    if (p.cwd != null) {
      const roots = Array.isArray(p.cwd) ? p.cwd : [p.cwd];
      rows = rows.filter((s) => roots.includes(s.cwd));
    }
    if (p.searchTerm != null) {
      const search = string(p.searchTerm).toLowerCase();
      rows = rows.filter(
        (s) =>
          s.preview.toLowerCase().includes(search) ||
          s.name?.toLowerCase().includes(search),
      );
    }
    if (Array.isArray(p.originators) && p.originators.length) {
      const clients = p.originators;
      rows = rows.filter((s) => clients.includes(s.originator));
    }
    if (Array.isArray(p.modelProviders) && p.modelProviders.length) {
      const selected = p.modelProviders;
      rows = rows.filter((s) => selected.includes(s.modelProvider));
    }
    if (Array.isArray(p.includedThreadIds)) {
      const selected = p.includedThreadIds;
      rows = rows.filter((s) => selected.includes(s.id));
    }
    if (Array.isArray(p.excludedThreadIds)) {
      const excluded = p.excludedThreadIds;
      rows = rows.filter((s) => !excluded.includes(s.id));
    }
    const order = p.sortDirection === "asc" ? 1 : -1;
    rows.sort(
      (a, b) =>
        order *
        ((p.sortKey === "created_at"
          ? a.createdAt - b.createdAt
          : a.updatedAt - b.updatedAt) || a.id.localeCompare(b.id)),
    );
    const slice = page(rows, p);
    const ids = slice.data
      .filter(
        (t) =>
          eligibleThread(t) &&
          this.sessions.get(t.id)?.agent.state.history.persisted !== false,
      )
      .map((t) => t.id);
    return {
      ...slice,
      backwardsCursor: null,
      readStates: this.receipts.list(ids),
    };
  }
  async #find(id: string) {
    if (!/^[0-9a-f-]{36}$/.test(id)) throw Error("invalid thread id");
    const entry = (await listSessions(this.settings, 1, id, true))[0];
    if (!entry) throw Error("unknown thread");
    return entry;
  }
  async #open(p: Dict, kind: "start" | "resume" | "fork") {
    const { rpc } = this.host;
    const id = kind === "start" ? undefined : string(p.threadId, "threadId");
    const active = id ? this.sessions.get(id) : undefined;
    let boundary: Resume["boundary"];
    if (kind === "fork") {
      if (p.beforeTurnId != null && !rpc.experimental)
        throw new RpcError(
          -32600,
          "thread/fork.beforeTurnId requires experimentalApi capability",
        );
      if (p.beforeTurnId != null && p.lastTurnId != null)
        throw new RpcError(
          -32600,
          "`beforeTurnId` cannot be combined with `lastTurnId`",
        );
      if (p.ephemeral === true && p.excludeTurns !== true)
        throw new RpcError(
          -32600,
          "ephemeral paginated thread/fork requires `excludeTurns: true`",
        );
      if (p.beforeTurnId != null)
        boundary = {
          mode: "before",
          turnId: string(p.beforeTurnId, "beforeTurnId"),
        };
      if (p.lastTurnId != null)
        boundary = {
          mode: "through",
          turnId: string(p.lastTurnId, "lastTurnId"),
        };
      // turn/completed can arrive before app_turn reaches the rollout.
      if (active && !active.ui.active && active.running) await active.ready();
    }
    if (kind === "resume" && !active && id) {
      const child = children(this.sessions.values()).get(id);
      if (child) return resumeChild(child, p);
    }
    if (kind === "resume" && active) {
      if (
        p.cwd != null &&
        (await realpath(string(p.cwd))) !== active.agent.state.settings.root
      )
        throw Error("different working directory");
      if (this.pool && active.agent.state.options.isolated)
        throw new RpcError(-32600, "cannot resume an isolated tool client");
      await active.access(p, true);
      const result = await active.response(!p.excludeTurns, true);
      const eventStream = eventStreamPage(active, p);
      return answer(result, () => {
        if (active.events.multiplexed)
          (
            active.ui.rpc as typeof active.ui.rpc & {
              attach(rpc: Connection): void;
            }
          ).attach(rpc);
        if (eventStream)
          rpc.notify("thread/events/replayed", {
            threadId: active.id,
            ...eventStream,
          });
        this.queue.dispatch(active);
      });
    }
    if (id && active?.ephemeral)
      throw Error("ephemeral threads do not have saved rollouts");
    const cwd =
      p.cwd ??
      active?.agent.state.settings.root ??
      (id ? (await this.#find(id)).cwd : this.host.args.root);
    if (!isAbsolute(string(cwd))) throw Error("expected an absolute cwd");
    if (
      this.accounts.pending &&
      (p.modelProvider ?? this.settings.provider) === "openai"
    )
      throw new RpcError(-32600, "account login in progress");
    const session = await Session.open(
      this.host,
      { ...p, cwd },
      id
        ? { id, fork: kind === "fork", boundary, crossRoot: p.cwd != null }
        : undefined,
      this.pool ? new Channel(this.pool, rpc) : rpc,
    );
    this.sessions.set(session.id, session);
    this.queue.bind(session);
    const payload = await session.response(!p.excludeTurns, kind === "resume");
    const eventStream = eventStreamPage(session, p);
    return answer(payload, () => {
      if (kind !== "resume")
        this.broadcast("thread/started", { thread: payload.thread });
      if (eventStream)
        rpc.notify("thread/events/replayed", {
          threadId: session.id,
          ...eventStream,
        });
      session.mcp.start();
      if (kind === "resume") this.queue.dispatch(session);
    });
  }
  async recover(id: string) {
    if (this.sessions.has(id)) return;
    // A recovered runtime has no subscriber until an actual resume. Loading a
    // rollout never replays an interrupted tool call or an old approval.
    const { cwd } = await this.#find(id);
    const channel = new Channel(this.pool!, this.host.rpc);
    channel.detach(this.host.rpc);
    const s = await Session.open(
      this.host,
      { cwd },
      { id, fork: false },
      channel,
    );
    this.sessions.set(id, s);
    this.queue.bind(s);
    s.mcp.start();
  }
  async #read(p: Dict) {
    const id = string(p.threadId, "threadId");
    const active = this.sessions.get(id);
    const include = p.includeTurns === true;
    if (active) return active.ui.describe(include);
    const child = children(this.sessions.values()).get(id);
    if (child) return child.ui.describe(include);
    const entry =
      (await listSessions(this.settings, 1, id, true, true))[0] ??
      (await this.#find(id));
    const turns = include ? (await readTranscript(entry)).map(replay) : [];
    return describe(this.settings, entry, entry.path, null, turns, {
      type: "notLoaded",
    });
  }
  async #metadata(p: Dict) {
    const rows = await listSessions(
      this.settings,
      10000,
      "",
      true,
      p.archived === true,
    );
    const data = rows.map((row) => ({
      threadId: row.id,
      cwd: row.cwd,
      model: row.model,
      modelProvider: row.model_provider ?? this.settings.provider,
      source: row.source ?? "appServer",
      createdAt: Date.parse(row.timestamp),
      updatedAt: (row.updatedAt ?? 0) * 1000,
      name: row.name ?? null,
      title: row.title ?? null,
      memoryMode: row.memory_mode ?? "disabled",
    }));
    return answer(page(data, p));
  }
  async #memory(p: Dict) {
    const id = string(p.threadId, "threadId");
    const session = this.sessions.get(id);
    if (!session?.agent.state.memory)
      return answer({ threadId: id, mode: "disabled", entries: [] });
    const snapshot = session.agent.state.memory.workspace.snapshot();
    const path = p.path == null ? undefined : string(p.path);
    const entries = [...snapshot]
      .filter(([name]) => !path || name === path || name.startsWith(path + "/"))
      .map(([name, content]) => ({ path: name, content }));
    return answer({ threadId: id, mode: "enabled", entries });
  }
  async #memoryMode(p: Dict) {
    const id = string(p.threadId, "threadId");
    const session = this.sessions.get(id);
    if (!session) throw new RpcError(-32600, "thread is not loaded");
    const mode = string(p.mode);
    if (mode !== "enabled" && mode !== "disabled" && mode !== "polluted")
      throw new RpcError(-32600, "invalid memory mode");
    if (mode === "enabled") {
      const identity = await this.system.call<{ scope: string }>(
        "memory/scope",
      );
      session.agent.state.history.configureMemory(identity.scope);
    } else session.agent.state.history.excludeMemory(mode);
    return answer({ threadId: id, mode });
  }
  async #searchStream(p: Dict) {
    const result = await this.#summary(p);
    if (p.requestId != null)
      this.broadcast("thread/search/partial", {
        requestId: p.requestId,
        data: result.data.map((thread) => ({
          thread,
          snippet: thread.preview ?? "",
        })),
      });
    return answer(result);
  }
  async #skills(p: Dict) {
    const requested =
      Array.isArray(p.cwds) && p.cwds.length ? p.cwds : [this.host.args.root];
    const data = [];
    for (const path of requested) {
      const cwd = await realpath(string(path));
      const system = new System(this.host.binary, cwd, this.host.home);
      try {
        const settings = await system.call<Settings>(
          "initialize",
          this.host.args.init,
        );
        const dirs = settings.trusted ? await projectPath(cwd) : [];
        const catalog = (await skills(settings, dirs, true)).map(
          ({ explicitOnly: _, ...x }) => ({
            ...x,
            pluginId: x.pluginId ?? null,
          }),
        );
        data.push({ cwd, skills: catalog, errors: [] });
      } finally {
        await system.close();
      }
    }
    return answer({ data });
  }
  async receive(method: string, p: Dict, notification: boolean) {
    const { rpc } = this.host;
    if (notification) return answer(null);
    if (method === "initialize") {
      if (this.#initialized) throw new RpcError(-32600, "Already initialized");
      const info = object(p.clientInfo);
      const name = string(info.name);
      const version = string(info.version);
      if (!name.trim() || /[\r\n]/.test(name + version))
        throw Error("invalid clientInfo");
      this.host.originator = name;
      this.settings.catalogOriginator = name;
      const caps = record(p.capabilities) ? p.capabilities : {};
      rpc.experimental = caps.experimentalApi === true;
      if (Array.isArray(caps.optOutNotificationMethods))
        for (const m of caps.optOutNotificationMethods)
          rpc.blockedNotifications.add(string(m));
      this.#initialized = true;
      this.pool?.clients.add(rpc);
      return answer({
        userAgent:
          "cordiact/" +
          assets.version +
          " (Linux; " +
          process.arch +
          ") (" +
          name +
          "; " +
          version +
          ")",
        codexHome: this.host.home,
        platformFamily: "unix",
        platformOs: "linux",
      });
    }
    if (!this.#initialized) throw new RpcError(-32002, "Not initialized");
    if (method.startsWith("thread/queue/"))
      return this.queue.handle(method, p, (id) => this.#find(id));
    if (method === "thread/settings/update" && !rpc.experimental)
      throw new RpcError(
        -32600,
        "thread/settings/update requires experimentalApi capability",
      );
    if (
      p.environments != null &&
      (!rpc.experimental ||
        !["thread/start", "turn/start", "thread/settings/update"].includes(
          method,
        ))
    )
      throw new RpcError(
        -32600,
        method +
          ".environments requires experimentalApi and a supported method",
      );
    if (p.dynamicTools != null || p.isolatedDynamicTools === true) {
      if (method !== "thread/start")
        throw new RpcError(-32600, "dynamic tools require thread/start");
      if (!rpc.experimental)
        throw new RpcError(
          -32600,
          "thread/start.dynamicTools requires experimentalApi capability",
        );
    }
    if (
      p.runtimeWorkspaceRoots != null &&
      ["thread/start", "thread/resume", "thread/fork", "turn/start"].includes(
        method,
      )
    ) {
      if (!rpc.experimental)
        throw new RpcError(
          -32600,
          method + ".runtimeWorkspaceRoots requires experimentalApi capability",
        );
      if (
        !Array.isArray(p.runtimeWorkspaceRoots) ||
        p.runtimeWorkspaceRoots.some(
          (path) => typeof path !== "string" || !isAbsolute(path),
        )
      )
        throw new RpcError(
          -32600,
          "invalid runtimeWorkspaceRoots: expected absolute paths",
        );
    }
    switch (method) {
      case "config/read":
      case "configRequirements/read":
      case "config/value/write":
      case "config/batchWrite":
        return configuration(
          method,
          p,
          this.system,
          this.host,
          this.sessions.values(),
          this.settings,
        );
      case "fuzzyFileSearch":
        return this.searches.search(p);
      case "fuzzyFileSearch/sessionStart":
      case "fuzzyFileSearch/sessionUpdate":
      case "fuzzyFileSearch/sessionStop":
        return this.searches.session(method, p, rpc.experimental);
      case "command/exec":
      case "command/exec/resize":
      case "command/exec/write":
      case "command/exec/terminate":
        return this.commands.handle(this.host, method, p);
      case "experimentalFeature/list": {
        const init = this.host.args.init;
        if (p.threadId == null)
          return answer(await featurePage(this.system, init, p));
        const id = string(p.threadId);
        const session = this.sessions.get(id);
        if (!session) throw new RpcError(-32600, "thread not found: " + id);
        return answer(
          await featurePage(
            session.system,
            {
              ...init,
              overrides: session.overrides,
            },
            p,
            session.agent.state.options.isolated,
          ),
        );
      }
      case "permissionProfile/list":
        return answer(page(this.settings.permissions?.profiles ?? [], p));
      case "collaborationMode/list":
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            "collaborationMode/list requires experimentalApi capability",
          );
        return answer({ data: collaborationModes });
      case "model/list":
        await ensureModels(this.system, this.settings);
        return answer(models(p, this.settings));
      case "account/read":
        return this.accounts.read(p);
      case "account/rateLimits/read": {
        const session =
          p.threadId == null ? null : this.sessions.get(string(p.threadId));
        if (session === undefined) throw new RpcError(-32600, "unknown thread");
        return this.accounts.limits(
          p,
          session?.system ?? this.system,
          session?.agent.state.settings.provider ?? this.settings.provider,
        );
      }
      case "account/login/start":
        return this.accounts.start(p);
      case "account/login/cancel":
        return this.accounts.cancel(p);
      case "account/logout":
        return this.accounts.logout();
      case "mcpServer/oauth/login":
      case "mcpServerStatus/list":
      case "mcpServer/tool/call":
      case "mcpServer/resource/read": {
        const mcp =
          p.threadId == null
            ? this.mcp
            : this.sessions.get(string(p.threadId))?.mcp;
        if (!mcp) throw new RpcError(-32600, "unknown thread");
        return mcp.handle(method, p);
      }
      case "plugin/search":
        if (!rpc.experimental)
          throw new RpcError(-32600, "plugin/search requires experimentalApi");
        return pluginRequest(
          new Catalog(
            this.system,
            this.settings,
            this.host.args.init,
            this.mcp.signal,
          ),
          method,
          p,
          this.broadcast.bind(this),
        );
      case "marketplace/add":
      case "marketplace/remove":
      case "marketplace/upgrade":
      case "plugin/list":
      case "plugin/read":
      case "plugin/install":
      case "plugin/installed":
      case "plugin/reconcile":
      case "plugin/uninstall":
      case "plugin/setEnabled":
        return pluginRequest(
          new Catalog(
            this.system,
            this.settings,
            this.host.args.init,
            this.mcp.signal,
          ),
          method,
          p,
          this.broadcast.bind(this),
        );
      case "profile/list":
      case "profile/read":
      case "profile/transaction":
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            method + " requires experimentalApi capability",
          );
        return profileRequest(this.settings, method, p, (event, payload) =>
          this.broadcast(event, payload),
        );
      case "hooks/list": {
        const session =
          p.threadId == null
            ? undefined
            : this.sessions.get(string(p.threadId));
        if (p.threadId != null && !session)
          throw new RpcError(-32600, "unknown thread");
        const active = session?.agent.state.settings ?? this.settings;
        const paths =
          Array.isArray(p.cwds) && p.cwds.length ? p.cwds : [active.root];
        const data = [];
        for (const raw of paths) {
          const cwd = await realpath(string(raw));
          if (session && active.root === cwd) {
            data.push(await hookList(active, this.mcp.signal));
            continue;
          }
          const system = new System(this.host.binary, cwd, this.host.home);
          try {
            const c = await system.call<Settings>(
              "initialize",
              this.host.args.init,
              this.mcp.signal,
            );
            data.push(await hookList(c, this.mcp.signal));
          } finally {
            await system.close();
          }
        }
        return answer({ data });
      }
      case "skills/list":
        return this.#skills(p);
      case "skills/config/write": {
        if (
          typeof p.enabled !== "boolean" ||
          (p.path == null) === (p.name == null) ||
          (p.path != null && !isAbsolute(string(p.path))) ||
          (p.name != null && !string(p.name).trim())
        )
          throw Error(
            "skills/config/write requires exactly one of path or name and a boolean enabled",
          );
        const config = await this.system.call<Settings["skills"]>(
          "config/skill",
          { path: p.path, name: p.name, enabled: p.enabled },
        );
        this.settings.skills = config;
        for (const session of this.sessions.values())
          session.agent.state.settings.skills = config;
        return answer({ effectiveEnabled: p.enabled }, () =>
          rpc.notify("skills/changed", {}),
        );
      }
      case "thread/start":
        return this.#open(p, "start");
      case "thread/fork":
        return this.#open(p, "fork");
      case "thread/resume":
        return this.#open(p, "resume");
      case "thread/events/replay": {
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            "thread/events/replay requires experimentalApi capability",
          );
        const id = string(p.threadId, "threadId");
        const session = this.sessions.get(id);
        if (!session) throw new RpcError(-32600, "thread is not loaded");
        return answer({
          threadId: id,
          ...session.events.page(p.cursor, p.limit),
        } satisfies { threadId: string } & ThreadEventPage);
      }
      case "thread/list":
        return answer(await this.#summary(p));
      case "thread/loaded/list":
        return answer(
          page(
            [
              ...this.sessions.keys(),
              ...children(this.sessions.values()).keys(),
            ],
            p,
          ),
        );
      case "thread/read": {
        const thread = await this.#read(p);
        const state =
          eligibleThread(thread) &&
          this.sessions.get(thread.id)?.agent.state.history.persisted !== false
            ? (this.receipts.list([thread.id])?.[thread.id] ?? null)
            : null;
        return answer({ thread, readState: state });
      }
      case "thread/memory/read":
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            method + " requires experimentalApi capability",
          );
        return this.#memory(p);
      case "thread/memoryMode/set":
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            method + " requires experimentalApi capability",
          );
        return this.#memoryMode(p);
      case "memory/status":
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            method + " requires experimentalApi capability",
          );
        return answer({
          enabled: this.settings.memories?.use_memories === true,
          generate: this.settings.memories?.generate_memories === true,
        });
      case "memory/reset":
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            method + " requires experimentalApi capability",
          );
        await this.system.call("memory/reset", {});
        return answer({});
      case "thread/metadata/list":
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            method + " requires experimentalApi capability",
          );
        return this.#metadata(p);
      case "thread/search/stream":
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            method + " requires experimentalApi capability",
          );
        return this.#searchStream(p);
      case "thread/readState/update": {
        if (!rpc.experimental)
          throw new RpcError(
            -32600,
            method + " requires experimentalApi capability",
          );
        const id = string(p.threadId);
        const operation = object(p.operation).type;
        if (operation !== "read" && operation !== "unread")
          throw Error("unknown read state operation");
        const expected = string(p.expectedRevision);
        const thread = await this.#read({ threadId: id });
        if (
          !eligibleThread(thread) ||
          this.sessions.get(id)?.agent.state.history.persisted === false
        )
          throw new RpcError(-32600, "thread read state unavailable");
        const { conflict, readState } = this.receipts.mark(
          id,
          expected,
          operation,
        );
        if (conflict)
          throw new RpcError(-32600, "read state changed", {
            reason: "readStateConflict",
            readState,
          });
        return answer({ readState }, () =>
          this.broadcast("thread/readState/changed", {
            threadId: id,
            readState,
          }),
        );
      }
      case "thread/items/list":
      case "thread/turns/list": {
        const { turns } = await this.#read({ ...p, includeTurns: true });
        return answer(
          method === "thread/items/list"
            ? itemPage(turns, p)
            : turnPage(turns, p),
        );
      }
      case "thread/name/set": {
        const threadId = string(p.threadId);
        const name = string(p.name).trim();
        const loaded = this.sessions.get(threadId);
        if (loaded) {
          await loaded.ready();
          await loaded.agent.state.history.name(name);
        } else {
          const entry = await this.#find(threadId);
          const history = await History.create(
            this.system,
            { ...this.settings, root: entry.cwd, history: null },
            entry.model,
            false,
            { id: threadId, fork: false },
          );
          try {
            await history.name(name);
          } finally {
            await history.close();
          }
        }
        return answer({}, () =>
          this.broadcast("thread/name/updated", { threadId, threadName: name }),
        );
      }
      case "thread/delete": {
        const threadId = string(p.threadId);
        if (
          p.savedSideChatIds != null &&
          (!Array.isArray(p.savedSideChatIds) || p.savedSideChatIds.length)
        )
          throw new RpcError(
            -32600,
            "cannot confirm saved side chat ownership",
          );
        const s = this.sessions.get(threadId);
        if (s) {
          await s.ready();
          if (!s.ephemeral) await s.agent.state.history.flush();
          await s.close();
          this.sessions.delete(threadId);
        }
        if (!s?.ephemeral)
          await deleteSession(this.system, this.settings, threadId);
        this.queue.storage.clear(threadId);
        return answer({}, () => this.broadcast("thread/deleted", { threadId }));
      }
      case "thread/archive":
      case "thread/unarchive": {
        const threadId = string(p.threadId);
        const archive = method === "thread/archive";
        const s = this.sessions.get(threadId);
        if (s) {
          if (!archive || s.ephemeral)
            throw Error("cannot move this loaded thread");
          await s.ready();
          await s.agent.state.history.flush();
          await s.close();
          this.sessions.delete(threadId);
        }
        const moved = await moveSession(
          this.system,
          this.settings,
          threadId,
          archive,
        );
        return answer(
          archive
            ? {}
            : {
                thread: describe(this.settings, moved, moved.path, null, [], {
                  type: "notLoaded",
                }),
              },
          () =>
            this.broadcast(archive ? "thread/archived" : "thread/unarchived", {
              threadId,
            }),
        );
      }
      case "thread/unsubscribe": {
        const id = string(p.threadId);
        const active = this.sessions.get(id);
        if (!active) return answer({ status: "notLoaded" });
        if (active.events.multiplexed) {
          const removed = (
            active.ui.rpc as typeof active.ui.rpc & {
              detach(rpc: Connection): boolean;
            }
          ).detach(rpc);
          return answer({ status: removed ? "unsubscribed" : "notSubscribed" });
        }
        await active.close();
        this.sessions.delete(id);
        return answer({ status: "unsubscribed" });
      }
    }
    if (
      ![
        "turn/start",
        "turn/settings/update",
        "review/start",
        "turn/interrupt",
        "turn/steer",
        "thread/settings/update",
        "thread/compact/start",
        "thread/prepareApprovedPlan",
        "thread/inject_items",
        "thread/guardianReview",
        "thread/shellCommand",
        "thread/backgroundTerminals/list",
        "thread/backgroundTerminals/terminate",
        "thread/backgroundTerminals/clean",
        "thread/revert",
        "thread/goal/get",
        "thread/goal/set",
        "thread/goal/clear",
      ].includes(method)
    )
      throw new RpcError(-32601, "Unknown method " + method);
    const id = string(p.threadId, "threadId");
    const s = this.sessions.get(id);
    const child = s ? undefined : children(this.sessions.values()).get(id);
    const owner = s?.agent ?? child?.ui.agent;
    if (!owner) throw Error("thread is not loaded");
    if (method.startsWith("thread/backgroundTerminals/")) {
      if (!rpc.experimental)
        throw new RpcError(
          -32600,
          method + " requires experimentalApi capability",
        );
      return answer(await terminals(owner, method, p));
    }
    if (!s) return childAction(child!, method, p);
    if (method === "thread/guardianReview") return s.guardianReview(p);
    if (method === "thread/shellCommand") return s.shell(p, this.host);
    if (method === "thread/inject_items") {
      await s.ready();
      const { history, settings } = s.agent.state;
      try {
        await history.inject(
          injections(p.items),
          settings.memories?.disable_on_external_context,
        );
      } catch (e) {
        throw new RpcError(-32600, errorText(e));
      }
      return answer({});
    }
    if (method === "thread/prepareApprovedPlan") {
      if (!rpc.experimental)
        throw new RpcError(
          -32600,
          "thread/prepareApprovedPlan requires experimentalApi capability",
        );
      await s.ready();
      return answer(await prepareApprovedPlan(s.agent, p));
    }
    if (method === "turn/start") return s.start(p);
    if (method === "thread/settings/update") return s.update(p);
    if (method === "turn/settings/update") return s.update(p);
    if (method === "review/start") return s.review(p);
    if (method === "turn/interrupt") return s.interrupt(p);
    if (method === "turn/steer") return s.steer(p);
    if (method === "thread/compact/start") return s.compact();
    if (method === "thread/revert") return s.revert(p);
    return s.goals(method, p);
  }
  async close() {
    this.mcp.close();
    await Promise.allSettled([
      this.accounts.close(),
      this.searches.close(),
      this.commands.close(),
      ...(this.pool
        ? [this.pool.detach(this.host.rpc)]
        : [...this.sessions.values()].map((s) => s.close())),
    ]);
    if (!this.pool) this.sessions.clear();
  }
}

export async function serve(args: Args, binary: string, signal: AbortSignal) {
  if (args.route === "app-server proxy") return proxy(args.v.sock, signal);
  if (args.words.length)
    throw Error("unsupported app-server operation " + args.words.join(" "));
  if (args.v.listen && args.v.listen !== "stdio://") {
    const managed =
      process.env.CORDIACT_MANAGED_DAEMON === "1" &&
      args.v.listen === "unix://" + localSocket();
    delete process.env.CORDIACT_MANAGED_DAEMON;
    const shutdown = new AbortController();
    const pool = new SessionPool(managed ? appHome() : undefined);
    try {
      return await listen(
        args,
        binary,
        AbortSignal.any([signal, shutdown.signal]),
        (wire, s) => connected(args, binary, s, wire, pool),
        managed ? () => shutdown.abort() : undefined,
      );
    } finally {
      await pool.close();
    }
  }
  if (Object.keys(websocketOptions(args)).length)
    throw Error("--ws-auth 需要 WebSocket 监听地址");
  return connected(args, binary, signal);
}

export async function connected(
  args: Args,
  binary: string,
  signal: AbortSignal,
  wire?: Wire,
  pool?: SessionPool,
) {
  const home = appHome();
  const system = new System(binary, args.root, home);
  const rpc = new Connection(wire);
  let server: Server | undefined;
  try {
    const settings = await system.call<Settings>(
      "initialize",
      args.init,
      signal,
    );
    server = new Server(
      { rpc, args, binary, home, originator: "cordiact" },
      system,
      settings,
      pool,
    );
    await pool?.restore(server.recover.bind(server));
    const receive = server.receive.bind(server);
    await rpc.listen(
      (method, p, notification) =>
        pool
          ? pool.enter(method, p, () => receive(method, p, notification))
          : receive(method, p, notification),
      signal,
    );
  } catch (e) {
    if (!signal.aborted) throw Error(errorText(e));
  } finally {
    await server?.close();
    await system.close();
  }
}
