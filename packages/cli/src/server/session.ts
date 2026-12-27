// Port of the session-facing subset of app-server/src/codex_message_processor
// and app-server/src/turn_state.rs from OpenAI Codex rust-v0.180.0 (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { isDeepStrictEqual } from "node:util";
import { realpath } from "node:fs/promises";
import type { UserInput } from "@codex-v2/UserInput";
import {
  Agent,
  dynamicCatalog,
  reviewHint,
  reviewTarget,
  System,
  object,
  record,
  errorText,
  string,
  integer,
  text,
  addUsage,
  zeroUsage,
  type Dict,
  type PermissionChange,
  type Content,
  type Settings,
  type Resume,
} from "@cordiact/agent";
import type { Args } from "../args.ts";
import { answer, RpcError, type Connection } from "./connection.ts";
import { ThreadUI } from "./interaction.ts";
import { replay, goal, started, turn } from "./protocol.ts";

const optional = (v: unknown) => (v == null ? undefined : string(v));
function inputItems(raw: unknown): UserInput[] {
  if (!Array.isArray(raw) || !raw.length)
    throw Error("input must contain at least one item");
  return raw.map((item): UserInput => {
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
      case "localImage":
        return { type: "localImage", path: string(value.path) };
      case "image": {
        const url = string(value.url);
        if (
          !/^data:image\/(jpeg|jpg|png|webp|gif);base64,[a-zA-Z0-9+\/=]+$/.test(
            url,
          )
        )
          throw Error("expected an inline image");
        return { type: "image", url };
      }
      default:
        throw Error("unsupported input type");
    }
  });
}
function configEdits(params: Dict) {
  if (params.config == null) return [];
  const changes: string[] = [];
  for (const [name, value] of Object.entries(object(params.config))) {
    if (
      !/^(model_reasoning_effort|model_verbosity|web_search|model_auto_compact_token_limit|features\.[a-z_]+)$/.test(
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
  readonly agent: Agent;
  #job?: Promise<void>;
  #cancel?: AbortController;
  #ephemeral: boolean;
  #reviewing = false;
  private constructor(
    system: System,
    ui: ThreadUI,
    agent: Agent,
    ephemeral: boolean,
  ) {
    this.system = system;
    this.ui = ui;
    this.agent = agent;
    this.#ephemeral = ephemeral;
  }
  static async open(host: Host, p: Dict, resume?: Resume) {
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
    const system = new System(host.binary, root, host.home);
    let agent: Agent | undefined;
    try {
      const defaults = host.args.init;
      const config = await system.call<Settings>("initialize", {
        ...defaults,
        runtime_workspace_roots: isolated ? [] : p.runtimeWorkspaceRoots,
        interactive: true,
        overrides: isolated ? [] : [...defaults.overrides, ...configEdits(p)],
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
      if (isolated) {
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
      const ui = new ThreadUI(host.rpc, host.originator);
      agent = await Agent.open({
        system,
        settings: config,
        interaction: ui,
        plugins: host.args.v.plugin,
        resume,
        options: {
          interactive: true,
          model: optional(p.model) ?? host.args.v.model ?? "",
          effort: host.args.v.effort,
          maxSteps: host.args.maxSteps,
          subagents: !isolated && !host.args.v["no-subagents"],
          dynamicTools,
          isolated,
          search: isolated ? "disabled" : undefined,
          ephemeral,
          baseInstructions: optional(p.baseInstructions),
          serviceTier: optional(p.serviceTier),
        },
      });
      ui.agent = agent;
      const session = new Session(system, ui, agent, !agent.state.history.path);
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
  response(includeTurns: boolean, resume: boolean) {
    const payload = {
      ...started(this.agent, this.ui.describe(includeTurns)),
      ...(this.agent.state.options.isolated
        ? { isolatedDynamicTools: true }
        : {}),
    };
    return resume
      ? {
          ...payload,
          collaborationMode: null,
          turnsBackwardsCursor: null,
          itemsBackwardsCursor: null,
          itemsRevision: null,
        }
      : payload;
  }
  async #read(input: UserInput[], signal: AbortSignal) {
    const items: Content[] = [];
    for (const item of input) {
      if (item.type === "text") items.push(text(item.text));
      if (item.type === "image" && "url" in item)
        items.push({ type: "input_image", image_url: item.url });
      if (item.type === "localImage") {
        const image = await this.system.call<{ url: string }>(
          "image/read",
          { path: item.path },
          signal,
        );
        items.push({ type: "input_image", image_url: image.url });
      }
    }
    return items;
  }
  async ready() {
    if (this.ui.active)
      throw new RpcError(-32600, "thread already has an active turn");
    await this.#job;
  }
  async access(p: Dict, resume = false) {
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
      p.runtimeWorkspaceRoots == null &&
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
      runtime_workspace_roots: p.runtimeWorkspaceRoots as string[] | undefined,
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
    await this.agent.changePermissions(change);
  }
  async start(p: Dict) {
    await this.ready();
    const { settings: c, options, history } = this.agent.state;
    if (p.cwd != null && (await realpath(string(p.cwd))) !== c.root)
      throw Error("start a new thread to change the working directory");
    const input = inputItems(p.input);
    if (
      options.isolated &&
      input.some((i) => i.type !== "text" && i.type !== "image")
    )
      throw new RpcError(
        -32600,
        "isolated threads accept only explicit text and inline media",
      );
    const model = optional(p.model) ?? options.model;
    const effort = optional(p.effort) ?? options.effort;
    const schema = p.outputSchema == null ? undefined : object(p.outputSchema);
    const tier =
      optional(p.serviceTierForTurn) ??
      optional(p.serviceTier) ??
      options.serviceTier;
    const current = turn(randomUUIDv7(), optional(p.clientTurnId) ?? null);
    await this.access(p);
    const previousTier = options.serviceTier;
    options.model = history.meta.model = model;
    options.effort = effort;
    options.schema = schema;
    options.serviceTier = tier;
    if (record(p.collaborationMode))
      options.planMode = p.collaborationMode.mode === "plan";
    this.ui.input = input;
    this.ui.active = current;
    const controller = new AbortController();
    this.#cancel = controller;
    const from = this.ui.turns.length;
    const execute = async () => {
      try {
        const content = await this.#read(input, controller.signal);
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
        if (p.serviceTierForTurn != null) options.serviceTier = previousTier;
      }
      for (const entry of this.ui.turns.slice(from)) {
        await history.flush({ type: "app_turn", turn: savedView(entry) });
      }
    };
    return answer({ turn: current }, () => {
      this.#job = execute()
        .catch((e) => this.ui.notice(errorText(e)))
        .finally(() => {
          this.#job = undefined;
          this.#cancel = undefined;
        });
    });
  }
  async review(p: Dict) {
    if (this.agent.state.options.isolated)
      throw new RpcError(-32600, "review unavailable on isolated threads");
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
    this.ui.active = current;
    this.#reviewing = true;
    const controller = new AbortController();
    this.#cancel = controller;
    const from = this.ui.turns.length;
    return answer(response, () => {
      this.#job = this.agent
        .review(target, controller.signal, current.id)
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
          this.#reviewing = false;
        });
    });
  }
  steer(p: Dict) {
    if (this.#reviewing) throw Error("cannot steer an active review");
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
    await this.agent.revert(before);
    this.ui.turns.length = 0;
    Object.assign(this.ui.cumulative, zeroUsage());
    for (const saved of this.agent.state.history.savedTurns) {
      this.ui.turns.push(replay(saved));
      addUsage(this.ui.cumulative, saved.usage);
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
    this.#cancel?.abort();
    try {
      await this.#job;
      await this.agent.close();
    } finally {
      await this.system.close();
    }
  }
}
