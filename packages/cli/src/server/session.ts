// Port of the session-facing subset of app-server/src/codex_message_processor
// and app-server/src/turn_state.rs from OpenAI Codex rust-v0.181.0-alpha.32 (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import { selection, type Selection } from "./environment.ts";
import { realpath } from "node:fs/promises";
import type { UserInput } from "@codex-v2/UserInput";
import {
  Agent,
  Receipts,
  InvalidReview,
  MissingModel,
  InvalidFork,
  dynamicCatalog,
  reviewHint,
  reviewTarget,
  System,
  object,
  errorText,
  string,
  integer,
  resolveContent,
  addUsage,
  zeroUsage,
  type Dict,
  type PermissionChange,
  type Settings,
  type Resume,
} from "@cordiact/agent";
import type { Args } from "../args.ts";
import {
  answer,
  RpcError,
  validateInputText,
  type Connection,
  type Endpoint,
} from "./connection.ts";
import { McpEditor } from "./mcp.ts";
import { ThreadUI } from "./interaction.ts";
import { ThreadEventStream } from "./event-stream.ts";
import { replay, goal, started, turn } from "./protocol.ts";

function disabledPlugins(v: unknown) {
  if (!Array.isArray(v) || v.some((id) => typeof id !== "string" || !id.trim()))
    throw new RpcError(-32600, "invalid disabledPluginIds");
  return [...new Set<string>(v)];
}
const optional = (v: unknown) => (v == null ? undefined : string(v));
export function inputItems(raw: unknown): UserInput[] {
  if (!Array.isArray(raw) || !raw.length)
    throw Error("input must contain at least one item");
  const items = raw.map((item): UserInput => {
    const value = object(item);
    switch (value.type) {
      case "text":
        return {
          type: "text",
          text: string(value.text),
          text_elements: Array.isArray(value.text_elements)
            ? value.text_elements
            : [],
        };
      case "skill":
      case "mention":
        return {
          type: value.type,
          name: string(value.name),
          path: string(value.path),
        };
      case "localAudio":
        return { type: "localAudio", path: string(value.path) };
      case "localImage":
      case "audio":
      case "image": {
        const detail = optional(value.detail);
        if (
          detail !== undefined &&
          detail !== "auto" &&
          detail !== "low" &&
          detail !== "high" &&
          detail !== "original"
        )
          throw Error("invalid image detail");
        if (value.type === "localImage")
          return { type: "localImage", path: string(value.path), detail };
        if (value.fileId != null) {
          const fileId = string(value.fileId);
          if (value.url != null || !fileId.trim())
            throw Error("expected a single media reference");
          return value.type === "image"
            ? { type: "image", fileId, detail }
            : { type: "audio", fileId };
        }
        const url = string(value.url);
        if (value.type === "audio") {
          if (
            !/^data:audio\/(wav|mpeg|mp4|webm|ogg);base64,[a-zA-Z0-9+\/=]+$/.test(
              url,
            )
          )
            throw Error("expected inline audio");
          return { type: "audio", url };
        }
        if (
          !/^data:image\/(jpeg|jpg|png|webp|gif);base64,[a-zA-Z0-9+\/=]+$/.test(
            url,
          )
        )
          throw Error("expected an inline image");
        return { type: "image", url, detail };
      }
      default:
        throw Error("unsupported input type");
    }
  });
  validateInputText(
    items.flatMap((item) => (item.type === "text" ? [item.text] : [])),
  );
  return items;
}
function sessionOptions(p: Dict) {
  const mode =
    p.collaborationMode == null ? undefined : object(p.collaborationMode);
  if (mode && mode.mode !== "plan" && mode.mode !== "default")
    throw new RpcError(-32600, "unsupported collaboration mode");
  const inner = mode?.settings == null ? undefined : object(mode.settings);
  const instructions = optional(inner?.developer_instructions);
  const model = optional(inner?.model) ?? optional(p.model);
  const effort = optional(inner?.reasoning_effort) ?? optional(p.effort);
  const tier = optional(p.serviceTier);
  const summary = optional(p.summary);
  const profile = optional(p.profile);
  if (
    summary !== undefined &&
    !["auto", "none", "concise", "detailed"].includes(summary)
  )
    throw new RpcError(-32600, "invalid reasoning summary");
  if (
    [model, effort, tier].some(
      (v) =>
        v != null && (!v.trim() || v.length > 512 || /[\x00-\x1f]/.test(v)),
    )
  )
    throw new RpcError(-32600, "invalid model, effort or service tier");
  return {
    model,
    profile,
    effort,
    summary,
    tier,
    instructions,
    plan: mode ? mode.mode === "plan" : undefined,
  };
}

function configEdits(params: Dict) {
  if (params.config == null) return [];
  const changes: string[] = [];
  for (const [name, value] of Object.entries(object(params.config))) {
    if (
      !/^(model_reasoning_effort|model_verbosity|web_search|model_auto_compact_token_limit|features\.[a-z_0-9]+)$/.test(
        name,
      )
    )
      throw Error("unsupported thread configuration key " + name);
    if (!["boolean", "string", "number"].includes(typeof value))
      throw Error("expected a scalar configuration value");
    changes.push(name + "=" + JSON.stringify(value));
  }
  return changes;
}

export interface Host {
  rpc: Connection;
  args: Args;
  binary: string;
  home: string;
  originator: string;
}
// A committed delta may include unchanged lines or a deleted file which
// was never part of the conversation. Keep the live preview out of rollouts.
function savedView(entry: import("@codex-v2/Turn").Turn) {
  return {
    ...entry,
    items: entry.items.map((item) =>
      item.type === "fileChange"
        ? {
            ...item,
            changes: item.changes.map((change) => ({ ...change, diff: "" })),
          }
        : item,
    ),
  };
}
export class Session {
  readonly system: System;
  readonly ui: ThreadUI;
  readonly mcp: McpEditor;
  readonly events: ThreadEventStream;
  readonly agent: Agent;
  readonly overrides: string[];
  #job?: Promise<void>;
  #cancel?: AbortController;
  #ephemeral: boolean;
  #localTask?: "review" | "shell";
  #assessing = false;
  private constructor(
    system: System,
    ui: ThreadUI,
    events: ThreadEventStream,
    agent: Agent,
    ephemeral: boolean,
    overrides: string[],
  ) {
    this.overrides = overrides;
    this.system = system;
    this.ui = ui;
    this.events = events;
    this.agent = agent;
    this.mcp = new McpEditor(system, agent.state.settings, ui.rpc, agent);
    this.#ephemeral = ephemeral;
  }
  static async open(
    host: Host,
    p: Dict,
    resume?: Resume,
    rpc: Endpoint = host.rpc,
  ) {
    if (
      p.isolatedDynamicTools != null &&
      typeof p.isolatedDynamicTools !== "boolean"
    )
      throw Error("expected isolatedDynamicTools to be a boolean");
    const isolated = p.isolatedDynamicTools === true;
    if (isolated) {
      if (resume || p.ephemeral !== true)
        throw new RpcError(
          -32600,
          "isolated tools require a fresh ephemeral thread",
        );
      if (
        !optional(p.baseInstructions)?.trim() ||
        !optional(p.developerInstructions)?.trim()
      )
        throw new RpcError(
          -32600,
          "isolated dynamic tools require explicit baseInstructions and developerInstructions",
        );
      if (
        !Array.isArray(p.environments) ||
        p.environments.length ||
        p.runtimeWorkspaceRoots != null ||
        p.selectedCapabilityRoots != null
      )
        throw new RpcError(
          -32600,
          "explicit isolation requires a thread without environments or capability roots",
        );
    }
    let dynamicTools;
    try {
      dynamicTools = dynamicCatalog(p.dynamicTools);
    } catch (e) {
      throw new RpcError(-32600, errorText(e));
    }
    const root = await realpath(optional(p.cwd) ?? host.args.root);
    const selected = await selection(p, root);
    const system = new System(host.binary, root, host.home);
    let agent: Agent | undefined;
    try {
      const defaults = host.args.init;
      const overrides = isolated
        ? []
        : [...defaults.overrides, ...configEdits(p)];
      const config = await system.call<Settings>("initialize", {
        ...defaults,
        runtime_workspace_roots: selected?.roots,
        interactive: true,
        overrides,
        provider: optional(p.modelProvider) ?? defaults.provider,
        approval: optional(p.approvalPolicy) ?? defaults.approval,
        reviewer: optional(p.approvalsReviewer) ?? defaults.reviewer,
        sandbox:
          optional(p.sandbox) ??
          (p.permissions == null ? defaults.sandbox : undefined),
        permission_profile:
          optional(p.permissions) ??
          (p.sandbox == null ? defaults.permission_profile : undefined),
      });
      config.catalogOriginator = host.originator;
      if (p.disabledPluginIds != null)
        config.disabledPluginIds = disabledPlugins(p.disabledPluginIds);
      if (isolated) {
        config.packages = [];
        config.instructions = string(p.developerInstructions);
        config.effort = null;
        config.compact_prompt = null;
        config.features = { goals: false, multi_agent: false };
        config.reviewer = "user";
      } else if (p.developerInstructions != null)
        config.instructions = [
          config.instructions,
          string(p.developerInstructions),
        ]
          .filter(Boolean)
          .join("\n\n");
      const ephemeral = p.ephemeral === true || !!host.args.v.ephemeral;
      const events = new ThreadEventStream(rpc);
      const ui = new ThreadUI(events, host.originator);
      agent = await Agent.open({
        system,
        settings: config,
        interaction: ui,
        plugins: host.args.v.plugin,
        resume,
        options: {
          interactive: true,
          launch: {
            source: "appServer",
            threadSource: optional(p.threadSource),
            explicit: [
              ...overrides.map((s) => s.split("=", 1)[0]!.trim()),
              ...(p.approvalsReviewer != null || defaults.reviewer
                ? ["approvals_reviewer"]
                : []),
              ...(p.sandbox != null ||
              p.permissions != null ||
              defaults.sandbox ||
              defaults.permission_profile
                ? ["sandbox_mode"]
                : []),
              ...(p.approvalPolicy != null || defaults.approval
                ? ["approval_policy"]
                : []),
              ...(host.args.v.effort ? ["model_reasoning_effort"] : []),
              ...(p.serviceTier != null ? ["service_tier"] : []),
            ],
          },
          model: optional(p.model) ?? host.args.v.model ?? "",
          profile: optional(p.profile),
          effort: host.args.v.effort,
          maxSteps: host.args.maxSteps,
          subagents: !isolated && !host.args.v["no-subagents"],
          dynamicTools,
          isolated,
          noEnvironment: selected?.disabled,
          search: isolated ? "disabled" : undefined,
          ephemeral,
          baseInstructions: optional(p.baseInstructions),
          serviceTier: optional(p.serviceTier),
        },
      });
      ui.agent = agent;
      const session = new Session(
        system,
        ui,
        events,
        agent,
        !agent.state.history.path,
        overrides,
      );
      const { history } = agent.state;
      if (!resume || resume.fork) {
        history.meta.source = "appServer";
        history.meta.client = host.originator;
      }
      for (const saved of history.savedTurns) {
        ui.turns.push(replay(saved));
        addUsage(ui.cumulative, saved.usage);
      }
      // A fresh fork is immediately addressable even before its first prompt.
      if (resume?.fork) await history.flush();
      return session;
    } catch (e) {
      await agent?.close();
      await system.close();
      if (e instanceof InvalidFork || e instanceof MissingModel)
        throw new RpcError(-32600, e.message);
      throw e;
    }
  }
  get id() {
    return this.agent.id;
  }
  get running() {
    return !!this.#job;
  }
  get ephemeral() {
    return this.#ephemeral;
  }
  async response(includeTurns: boolean, resume: boolean) {
    const payload = {
      ...started(this.agent, this.ui.describe(includeTurns)),
      instructionSources: await this.agent.instructionSources(),
      ...(this.agent.state.options.isolated
        ? { isolatedDynamicTools: true }
        : {}),
    };
    if (resume) this.ui.replayPending();
    return resume
      ? {
          ...payload,
          collaborationMode: this.agent.state.history.preferences
            ? this.#settings().collaborationMode
            : null,
          turnsBackwardsCursor: null,
          itemsBackwardsCursor: null,
          itemsRevision: null,
        }
      : payload;
  }
  async ready() {
    if (this.ui.active || this.#assessing)
      throw new RpcError(-32600, "thread already has an active turn");
    await this.#job;
  }
  async access(p: Dict, resume = false, proposed?: Selection) {
    const selected =
      proposed ?? (await selection(p, this.agent.state.settings.root));
    if (
      this.agent.state.options.isolated &&
      (p.sandbox != null ||
        p.sandboxPolicy != null ||
        p.permissions != null ||
        p.runtimeWorkspaceRoots != null ||
        (p.environments != null &&
          (!Array.isArray(p.environments) || p.environments.length)))
    )
      throw new RpcError(
        -32600,
        "cannot attach environments to an isolated thread",
      );
    if (
      p.permissions == null &&
      selected == null &&
      p.sandboxPolicy == null &&
      p.sandbox == null &&
      p.approvalPolicy == null &&
      p.approvalsReviewer == null
    )
      return;
    if ((resume && p.sandboxPolicy != null) || (!resume && p.sandbox != null))
      throw Error(resume ? "expected sandbox" : "expected sandboxPolicy");
    if (p.permissions != null && (p.sandbox != null || p.sandboxPolicy != null))
      throw Error("select either permissions or a sandbox policy");
    const c = this.agent.state.settings;
    const change: PermissionChange = {
      runtime_workspace_roots: selected?.roots,
      permission_profile: optional(p.permissions),
      approval: optional(p.approvalPolicy) as PermissionChange["approval"],
      reviewer: optional(p.approvalsReviewer) as PermissionChange["reviewer"],
    };
    // A named profile can contain deny rules the legacy wire type cannot
    // express. An editor echo of that projection must not discard them.
    if (p.sandbox != null && p.sandbox !== c.sandbox)
      change.sandbox = string(p.sandbox) as PermissionChange["sandbox"];
    if (p.sandboxPolicy != null) {
      const policy = object(p.sandboxPolicy);
      const active = started(this.agent, this.ui.describe(false)).sandbox;
      if (!isDeepStrictEqual(policy, active))
        change.sandbox_policy = policy as PermissionChange["sandbox_policy"];
    }
    await this.agent.changePermissions(change, undefined, selected?.disabled);
  }
  async #selection(p: Dict) {
    const { settings, options } = this.agent.state;
    const selected = await selection(p, settings.root);
    if (!selected && p.cwd != null && !options.isolated)
      return { disabled: false, roots: [settings.root] };
    return selected;
  }
  #settings() {
    const thread = this.ui.describe(false);
    const current = started(this.agent, thread);
    const { options, settings } = this.agent.state;
    return {
      disabledPluginIds: settings.disabledPluginIds ?? [],
      cwd: current.cwd,
      environments: thread.environments,
      approvalPolicy: current.approvalPolicy,
      approvalsReviewer: current.approvalsReviewer,
      sandboxPolicy: current.sandbox,
      activePermissionProfile: current.activePermissionProfile,
      model: current.model,
      modelProvider: current.modelProvider,
      serviceTier: current.serviceTier,
      effort: current.reasoningEffort,
      summary: settings.reasoning_summary as
        import("@codex-protocol/ReasoningSummary").ReasoningSummary | null,
      collaborationMode: {
        mode: options.planMode ? ("plan" as const) : ("default" as const),
        settings: {
          model: current.model,
          reasoning_effort: current.reasoningEffort,
          developer_instructions: options.collaborationInstructions ?? null,
        },
      },
      multiAgentMode: current.multiAgentMode,
      personality: null,
    };
  }
  #notifySettings(before: unknown) {
    if (!this.ui.rpc.experimental) return;
    const threadSettings = this.#settings();
    if (!isDeepStrictEqual(before, threadSettings))
      this.ui.rpc.notify("thread/settings/updated", {
        threadId: this.id,
        threadSettings,
      } satisfies import("@codex-v2/ThreadSettingsUpdatedNotification").ThreadSettingsUpdatedNotification);
  }
  async update(p: Dict) {
    await this.ready();
    const { settings, options } = this.agent.state;
    if (p.cwd != null && (await realpath(string(p.cwd))) !== settings.root)
      throw new RpcError(
        -32600,
        "start a new thread to change the working directory",
      );
    if (p.runtimeWorkspaceRoots != null)
      throw new RpcError(-32600, "unsupported thread setting");
    const disabled =
      p.disabledPluginIds != null
        ? disabledPlugins(p.disabledPluginIds)
        : undefined;
    const selected = await this.#selection(p);
    const changes = sessionOptions(p);
    const before = this.#settings();
    await this.access(p, false, selected);
    if (disabled) settings.disabledPluginIds = disabled;
    if (changes.model) options.model = changes.model;
    if (changes.effort) options.effort = changes.effort;
    if (changes.summary) settings.reasoning_summary = changes.summary;
    if ("serviceTier" in p) options.serviceTier = changes.tier;
    if (changes.plan !== undefined) {
      options.planMode = changes.plan;
      options.collaborationInstructions = changes.instructions;
    }
    await this.agent.saveSettings();
    return answer({}, () => this.#notifySettings(before));
  }
  drain?: () => void;
  async start(p: Dict, claim?: () => void) {
    await this.ready();
    const { settings: c, options, history } = this.agent.state;
    if (p.cwd != null && (await realpath(string(p.cwd))) !== c.root)
      throw Error("start a new thread to change the working directory");
    const input = inputItems(p.input);
    const selected = await this.#selection(p);
    if (
      (options.isolated || (selected?.disabled ?? options.noEnvironment)) &&
      input.some(
        (i) => i.type !== "text" && i.type !== "image" && i.type !== "audio",
      )
    )
      throw new RpcError(
        -32600,
        "turns without environments accept only explicit text and inline media",
      );
    const changes = sessionOptions(p);
    const before = this.ui.rpc.experimental ? this.#settings() : undefined;
    const model = changes.model ?? options.model;
    const effort = changes.effort ?? options.effort;
    const schema = p.outputSchema == null ? undefined : object(p.outputSchema);
    const previousTier =
      "serviceTier" in p ? changes.tier : options.serviceTier;
    const tier = optional(p.serviceTierForTurn);
    const current = turn(randomUUIDv7(), optional(p.clientTurnId) ?? null);
    await this.access(p, false, selected);
    options.model = history.meta.model = model;
    options.effort = effort;
    options.schema = schema;
    options.serviceTier = previousTier;
    options.serviceTierForTurn = tier;
    if (changes.summary) c.reasoning_summary = changes.summary;
    if (changes.plan !== undefined) {
      options.planMode = changes.plan;
      options.collaborationInstructions = changes.instructions;
    }
    claim?.();
    this.ui.clientUserMessageId = optional(p.clientUserMessageId);
    this.ui.input = input;
    this.ui.active = current;
    const controller = new AbortController();
    this.#cancel = controller;
    const from = this.ui.turns.length;
    const execute = async () => {
      try {
        const { content } = await resolveContent(
          this.system,
          options.model,
          input,
          controller.signal,
          this.agent.state.settings,
        );
        await this.agent.runContent(
          content,
          controller.signal,
          current.id,
          input.filter((i) => i.type === "skill"),
        );
      } catch (e) {
        if (this.ui.active)
          this.ui.finish(errorText(e), controller.signal.aborted);
      } finally {
        options.schema = undefined;
        options.serviceTierForTurn = undefined;
      }
      for (const entry of this.ui.turns.slice(from)) {
        await history.flush({ type: "app_turn", turn: savedView(entry) });
      }
    };
    return answer({ turn: current }, () => {
      if (before) this.#notifySettings(before);
      this.#job = execute()
        .catch((e) => this.ui.notice(errorText(e)))
        .finally(() => {
          this.#job = undefined;
          this.#cancel = undefined;
          if (!controller.signal.aborted && current.status === "completed")
            this.drain?.();
        });
    });
  }
  async review(p: Dict) {
    if (
      this.agent.state.options.isolated ||
      this.agent.state.options.noEnvironment
    )
      throw new RpcError(-32600, "review requires an execution environment");
    await this.ready();
    if (p.delivery != null && p.delivery !== "inline")
      throw Error("only inline review delivery is supported");
    const target = reviewTarget(p.target);
    const current = turn(randomUUIDv7());
    const response: import("@codex-v2/ReviewStartResponse").ReviewStartResponse =
      {
        turn: {
          ...current,
          rootTurnId: null,
          items: [
            {
              type: "userMessage",
              id: current.id,
              clientId: null,
              content: [
                { type: "text", text: reviewHint(target), text_elements: [] },
              ],
              startedAtMs: null,
              completedAtMs: null,
            },
          ],
        },
        reviewThreadId: this.id,
      };
    return this.#local(current, response, "review", (signal) =>
      this.agent.review(target, signal, current.id),
    );
  }
  async shell(p: Dict, host: Host) {
    const command = string(p.command, "command").trim();
    if (!command) throw new RpcError(-32600, "command must not be empty");
    if (command.includes("\0")) throw new RpcError(-32602, "invalid command");
    const timeoutMs = p.timeoutMs == null ? undefined : Number(p.timeoutMs);
    if (
      timeoutMs != null &&
      (typeof p.timeoutMs !== "number" ||
        !Number.isSafeInteger(timeoutMs) ||
        timeoutMs < 0 ||
        timeoutMs > 2147483647)
    )
      throw new RpcError(
        -32602,
        "thread/shellCommand timeoutMs must be non-negative, got " +
          String(p.timeoutMs),
      );
    const { options } = this.agent.state;
    if (options.isolated || options.noEnvironment)
      throw new RpcError(-32600, "shell is unavailable in this session");
    const request = {
      command,
      timeoutMs,
      binary: host.binary,
      init: host.args.init,
    };
    const active = this.agent.shellTurnId;
    if (active && active === this.ui.active?.id) {
      const acknowledged = Promise.withResolvers<void>();
      this.agent.attachUserCommand(request, active, acknowledged.promise);
      return answer({}, acknowledged.resolve);
    }
    await this.ready();
    const current = turn(randomUUIDv7());
    return this.#local(current, {}, "shell", (signal) =>
      this.agent.userCommand(request, signal, current.id),
    );
  }
  #local<T>(
    current: ReturnType<typeof turn>,
    response: T,
    kind: "review" | "shell",
    execute: (signal: AbortSignal) => Promise<unknown>,
  ) {
    this.ui.active = current;
    this.#localTask = kind;
    const controller = new AbortController();
    this.#cancel = controller;
    const from = this.ui.turns.length;
    return answer(response, () => {
      this.#job = execute(controller.signal)
        .then(
          () => {},
          (e) => {
            if (this.ui.active)
              this.ui.finish(errorText(e), controller.signal.aborted);
          },
        )
        .then(async () => {
          for (const entry of this.ui.turns.slice(from))
            await this.agent.state.history.flush({
              type: "app_turn",
              turn: savedView(entry),
            });
        })
        .catch((e) => this.ui.notice(errorText(e)))
        .finally(() => {
          this.#cancel = undefined;
          this.#job = undefined;
          this.#localTask = undefined;
        });
    });
  }
  steer(p: Dict) {
    if (this.#localTask)
      throw Error("cannot steer an active " + this.#localTask);
    if (!this.ui.active || this.ui.active.id !== p.expectedTurnId)
      throw Error("turn id does not match an active turn");
    const values = inputItems(p.input);
    const content = values
      .map((item) => {
        if (item.type !== "text") throw Error("steering accepts text input");
        return item.text;
      })
      .join("\n");
    if (!content.trim()) throw Error("empty steering input");
    this.ui.steer(content);
    return answer({ turnId: this.ui.active.id });
  }
  interrupt(p: Dict) {
    if (!this.ui.active || p.turnId !== this.ui.active.id)
      throw Error("turn id does not match an active turn");
    return answer({}, () => this.#cancel?.abort());
  }
  async revert(p: Dict) {
    const before = string(p.beforeTurnId, "beforeTurnId");
    if (this.ephemeral)
      throw new RpcError(
        -32600,
        "ephemeral threads do not support thread/revert",
      );
    if (
      !this.ui.turns.some((t) => t.id === before) &&
      this.ui.active?.id !== before
    )
      throw Error("turn not found: " + before);
    this.#cancel?.abort();
    await this.#job;
    const db = new Receipts(this.agent.state.settings.home);
    const state = db.list([this.id])?.[this.id];
    await this.agent.revert(before);
    this.ui.turns.length = 0;
    Object.assign(this.ui.cumulative, zeroUsage());
    for (const saved of this.agent.state.history.savedTurns) {
      this.ui.turns.push(replay(saved));
      addUsage(this.ui.cumulative, saved.usage);
    }
    const cursor = state?.firstUnread;
    if (
      state &&
      cursor?.type === "turn" &&
      !this.ui.turns.some((t) => t.id === cursor.turnId)
    ) {
      const retired = db.mark(this.id, state.revision, "read");
      if (!retired.conflict) this.ui.readState(retired.readState);
    }
    const available = this.ui.turns.length > 0;
    return answer(
      {
        thread: this.ui.describe(false),
        turnsBackwardsCursor: available ? "0" : null,
        itemsBackwardsCursor: this.ui.turns.some((t) => t.items.length > 0)
          ? "0"
          : null,
      } satisfies import("@codex-v2/ThreadRevertResponse").ThreadRevertResponse,
      () => {
        this.ui.rpc.notify("thread/reverted", { threadId: this.id });
        this.ui.notifyGoal();
      },
    );
  }
  async guardianReview(p: Dict) {
    if (!this.ui.rpc.experimental)
      throw new RpcError(
        -32600,
        "thread/guardianReview requires experimentalApi capability",
      );
    await this.ready();
    const controller = new AbortController();
    this.#cancel = controller;
    this.#assessing = true;
    // The stdio reader must stay available to answer other threads and close
    // pending requests on disconnect while this assessment is sampling.
    const result = this.agent
      .guardianReview(p, controller.signal)
      .catch((e) => {
        if (e instanceof InvalidReview) throw new RpcError(-32600, e.message);
        throw new RpcError(
          -32603,
          "Guardian review failed: no valid assessment received",
        );
      })
      .finally(() => {
        this.#assessing = false;
        this.#cancel = undefined;
        this.#job = undefined;
      });
    this.#job = result.then(
      () => {},
      () => {},
    );
    return answer(result);
  }
  async compact() {
    if (this.agent.state.options.isolated)
      throw new RpcError(-32600, "compaction unavailable on isolated threads");
    await this.ready();
    const controller = new AbortController();
    this.#cancel = controller;
    const current = turn(randomUUIDv7());
    this.ui.active = current;
    return answer({}, () => {
      this.ui.event({ type: "turn.started" }, { turnId: current.id });
      this.#job = this.agent
        .compact(controller.signal)
        .then(
          () => {
            this.ui.rpc.notify("thread/compacted", this.ui.ids);
            this.ui.finish();
          },
          (e) => this.ui.finish(errorText(e), controller.signal.aborted),
        )
        .finally(() => {
          this.#cancel = undefined;
          this.#job = undefined;
        });
    });
  }
  async goals(method: string, p: Dict) {
    const h = this.agent.state.history;
    if (method === "thread/goal/get") return answer({ goal: goal(h.goal) });
    await this.ready();
    const clear = method === "thread/goal/clear";
    const existed = !!h.goal;
    if (clear) await this.agent.goal("clear");
    else {
      const budget =
        p.tokenBudget == null ? null : integer(p.tokenBudget, 0, 1);
      if (
        p.status != null &&
        !["active", "paused", "complete", "blocked"].includes(string(p.status))
      )
        throw Error("unsupported goal status");
      if (p.objective != null)
        await this.agent.setObjective(string(p.objective), budget);
      if (!h.goal) throw Error("missing goal");
      if ("tokenBudget" in p) h.goal.tokenBudget = budget;
      if (
        p.status === "active" ||
        p.status === "paused" ||
        p.status === "complete" ||
        p.status === "blocked"
      )
        h.goal.status = p.status;
      if (
        h.goal.status === "active" &&
        h.goal.tokenBudget != null &&
        h.goal.tokensUsed >= h.goal.tokenBudget
      )
        h.goal.status = "budget_limited";
      await h.saveGoal();
    }
    return answer(clear ? { cleared: existed } : { goal: goal(h.goal) }, () =>
      this.ui.notifyGoal(),
    );
  }
  async close() {
    this.drain = undefined;
    this.mcp.close();
    this.#cancel?.abort();
    try {
      await this.#job;
      await this.agent.close();
    } finally {
      await this.system.close();
    }
  }
}
