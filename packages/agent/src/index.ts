import { beginHooks, endHooks } from "./hooks/runtime.ts";
import { resolveContent } from "./loop/user-input.ts";
export { resolveContent };
export {
  hookList,
  declarations as hookDeclarations,
} from "./hooks/discovery.ts";
export { Catalog, marketplaceSource } from "./market/catalog.ts";
export {
  selection as pluginSelection,
  type Market,
  type PluginEntry,
  type Source as PluginSource,
} from "./market/manifest.ts";
export { capabilities as pluginCapabilities } from "./market/activation.ts";
import { promptItems } from "./loop/prompt-debug.ts";
import { isDeepStrictEqual } from "node:util";
import { randomUUIDv7 } from "node:crypto";
import { readFile, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { assets, catalogDefault } from "./assets.ts";
import { ensureModels, MissingModel } from "./loop/catalog.ts";
export { ensureModels, MissingModel };
import {
  initialContext,
  instructions,
  skills,
  projectPath,
  text,
} from "./loop/context.ts";
import { restorePreferences, turnPreferences } from "./loop/preferences.ts";
import { History, type Resume } from "./loop/history.ts";
import { reviewTask, type ReviewTarget } from "./loop/review.ts";
import { skillBodies } from "./loop/skills.ts";
import { autoReview } from "./loop/guardian.ts";
import { recordedReview } from "./loop/recorded-review.ts";
export { Receipts, eligibleThread } from "./loop/receipts.ts";
export { queuedInput, Submissions, type Submission } from "./loop/queue.ts";
export { InvalidFork } from "./loop/fork.ts";
export { InvalidReview } from "./loop/recorded-review.ts";
import { startMemories } from "./memories/index.ts";
import { memoryTools } from "./memories/tools.ts";
import { sample } from "./loop/model.ts";
import { compact, prepare, runTurn } from "./loop/run.ts";
import { Plugins } from "./plugins.ts";
import { RuntimeComposition } from "./composition.ts";
export {
  RuntimeComposition,
  ProfileStore,
  parseProfile,
  parseBundle,
  type BundleManifest,
  type BundleLayer,
  type BundleRef,
  type BundleSource,
  type CompositionStatus,
  type ProfileManifest,
  type ResolvedBundle,
} from "./composition.ts";
export { CapabilityRegistry } from "./capabilities.ts";
export type { CapabilityMap, CapabilityDecorator } from "./capabilities.ts";
export { ToolPipeline } from "./tools/pipeline.ts";
export type {
  ToolCall,
  ToolCallContext,
  ToolCallResult,
  ToolNext,
  ToolPipelineMiddleware,
} from "./tools/pipeline.ts";
export { EventBus } from "./event-bus.ts";
export type { EventMap, EventName, EventListener } from "./event-bus.ts";
export {
  ApprovalLifecycle,
  type ApprovalLifecycleEvent,
  type ApprovalLifecycleListener,
  type ApprovalLifecycleStatus,
} from "./approval-lifecycle.ts";
export type { AgentEventMap } from "./plugins.ts";
export type { AgentCapabilityMap } from "./plugins.ts";
export {
  resolveEffectiveSettings,
  settingsPrecedence,
  type SettingsLayers,
  type SettingsPatch,
} from "./settings.ts";
export { PromptSectionAssembler } from "./loop/prompt-sections.ts";
export type {
  PromptMessage,
  PromptRole,
  PromptSection,
} from "./loop/prompt-sections.ts";
export {
  SessionEventLog,
  SessionProjection,
  JsonlSessionEventStore,
  appendPersistedEvent,
  restoreSessionEventLog,
  type SessionEventPersistence,
  type SessionEventRecord,
  type SessionReducer,
} from "./session-events.ts";
import type { Requests } from "./system.ts";
import {
  userShell,
  AuxiliaryCommands,
  type UserCommand,
} from "./loop/user-shell.ts";
import { approvedPlan } from "./loop/approved-plan.ts";
export { InvalidPlan } from "./loop/approved-plan.ts";
import { recap } from "./loop/recap.ts";
import { temporarySide } from "./loop/side.ts";
import { AgentGroup, agentTools, closeSessions } from "./tools/agents.ts";
import { controlTools, continuation, userGoal } from "./tools/control.ts";
import { codeTools } from "./tools/code.ts";
import { dynamicCatalog, dynamicTools } from "./tools/dynamic.ts";
export { dynamicCatalog };
export { background, terminate, clean } from "./tools/background.ts";
export {
  ProcessLifecycle,
  processLifecycle,
  type ProcessLifecycleEvent,
  type ProcessLifecycleListener,
  type ProcessLifecycleStatus,
} from "./tools/background.ts";
export { timeline } from "./loop/activities.ts";
export { injections } from "./loop/injection.ts";
export { accountLimits, statusLimits } from "./loop/rate-limits.ts";
export { proposalParts } from "./loop/proposal.ts";
export { collaborationModes } from "./loop/collaboration.ts";
export { mcpPages, mcpCatalog, mcpAllowed } from "./tools/mcp-catalog.ts";
export { callMcp } from "./tools/elicitation.ts";
export { mcpChoices, validMcpField } from "./tools/elicitation.ts";
import { editTools, planTools } from "./tools/edit.ts";
import { mcpTools } from "./tools/mcp.ts";
import { permissionTools } from "./tools/permissions.ts";
import { shellTools } from "./tools/shell.ts";
import { Turn, type SessionState } from "./turn.ts";
import { forgetResponse } from "./loop/continuation.ts";
import {
  type PermissionChange,
  type Access,
  type Interaction,
  type Content,
  type Settings,
  type SkillSelection,
  type SessionOptions,
} from "./types.ts";
export * from "./types.ts";
export { reviewTarget, reviewHint, type ReviewTarget } from "./loop/review.ts";
export { System, appHome } from "./system.ts";
export {
  assets,
  bundledModels,
  defaultModel,
  modelInfo,
  catalogDefault,
  catalogModels,
} from "./assets.ts";
export {
  History,
  listSessions,
  findSession,
  moveSession,
  savedSession,
  deleteSession,
  readTranscript,
  interrupted,
  type SavedTurn,
  type Resume,
} from "./loop/history.ts";
export { parsePermissions, describePermissions } from "./tools/permissions.ts";
export { text, skills, projectPath } from "./loop/context.ts";

export function defaults() {
  const plugins = new Plugins();
  plugins.provide("context", initialContext);
  plugins.provide("skills", skillBodies);
  plugins.provide("sample", sample);
  plugins.provide("loop", runTurn);
  plugins.provide("guardian", autoReview);
  plugins.provide("recorded-review", recordedReview);
  plugins.provide("review", reviewTask);
  plugins.provide("side", temporarySide);
  plugins.provide("recap", recap);
  plugins.provide("approved-plan", approvedPlan);
  plugins.provide("user-shell", userShell);
  plugins.provide("memories", startMemories);
  plugins.tools("codex-shell", shellTools);
  plugins.tools("codex-permissions", permissionTools);
  plugins.tools("codex-mcp", mcpTools);
  plugins.tools("codex-plan", planTools);
  plugins.tools("codex-edit", editTools);
  plugins.tools("codex-memory-tools", memoryTools);
  plugins.tools("codex-code-mode", codeTools);
  plugins.tools("codex-dynamic", dynamicTools);
  plugins.tools("codex-multi-agent", agentTools);
  plugins.tools("codex-control", controlTools);
  plugins.capabilities.provide("llm", sample);
  plugins.capabilities.provide("systemPrompt", initialContext);
  plugins.capabilities.provide("tools", (turn) => plugins.definitions(turn));
  return plugins;
}
async function installation(home: string, ephemeral: boolean) {
  const id = randomUUIDv7();
  if (ephemeral) return id;
  const path = join(home, "installation-id");
  try {
    await writeFile(path, id, { flag: "wx", mode: 0o600 });
    return id;
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== "EEXIST") throw e;
  }
  const old = (await readFile(path, "utf8")).trim();
  return /^[a-f0-9-]{36}$/.test(old) ? old : id;
}
interface OpenSession {
  system: Requests;
  seed?: (history: History) => Promise<void>;
  approvedPlan?: string;
  settings: Settings;
  options: SessionOptions;
  interaction: Interaction;
  plugins?: string[];
  resume?: Resume;
}

export class Agent {
  readonly state: SessionState;
  #busy = false;
  #live?: Turn;
  private constructor(state: SessionState) {
    this.state = state;
  }
  static async open(input: OpenSession) {
    const { system, settings, interaction, options } = input;
    const plugins = defaults();
    let history: History | undefined;
    try {
      if (options.isolated && (!options.ephemeral || input.resume))
        throw Error("isolation requires a fresh ephemeral thread");
      if (!options.isolated)
        for (const path of input.plugins ?? []) await plugins.load(path);
      if (options.profile) {
        if (!/^[a-z][a-z0-9._-]{0,127}$/.test(options.profile))
          throw Error("invalid profile name");
        const composition = new RuntimeComposition(
          join(settings.home, "profiles", options.profile),
          assets.version,
        );
        const status = await plugins.apply(composition);
        if (status.status === "restart-required")
          throw Error("profile requires daemon restart: " + status.reason);
        if (status.status === "failed") throw Error(status.reason);
      }
      await ensureModels(system, settings);
      history = await History.create(
        system,
        settings,
        options.model,
        options.ephemeral,
        input.resume,
      );
      if (history.meta.no_environment && options.noEnvironment == null) {
        options.noEnvironment = true;
        Object.assign(
          settings,
          await system.call<Access>("permissions/select", {
            runtime_workspace_roots: [],
          }),
        );
      }
      await history.selectEnvironment(!!options.noEnvironment);
      if (interaction.dynamic) {
        if (options.dynamicTools?.length)
          history.meta.dynamic_tools = options.dynamicTools;
        else if (history.meta.dynamic_tools)
          options.dynamicTools = dynamicCatalog(history.meta.dynamic_tools);
      }
      const selectedModel = options.model;
      const serverFork =
        input.resume?.fork && options.launch?.source === "appServer";
      if (!options.model)
        options.model =
          (!serverFork && history.meta.model) ||
          settings.model ||
          catalogDefault(settings);
      if (!options.model) throw new MissingModel();
      if (options.launch && !options.isolated) {
        const { source, threadSource, explicit = [] } = options.launch;
        if (!input.resume || input.resume.fork) {
          history.meta.source = source;
          history.meta.thread_source =
            threadSource ?? history.meta.thread_source;
        }
        const saved = history.meta.conversation;
        if (saved && !serverFork) {
          if (!explicit.includes("model_reasoning_effort"))
            options.effort ??= saved.effort;
          if (!explicit.includes("model_reasoning_summary") && saved.summary)
            settings.reasoning_summary = saved.summary;
          if (!explicit.includes("service_tier") && saved.tier)
            options.serviceTier = saved.tier;
          if (
            !explicit.includes("agents.enabled") &&
            typeof saved.subagents === "boolean" &&
            !settings.agents?.v2_enabled
          )
            options.subagents = saved.subagents;
          if (
            !explicit.includes("memories.use_memories") &&
            settings.memories &&
            typeof saved.readMemories === "boolean"
          )
            settings.memories = {
              ...settings.memories,
              use_memories: saved.readMemories,
            };
          if (
            !explicit.includes("approvals_reviewer") &&
            saved.reviewer === "user" &&
            settings.reviewer !== "user"
          )
            Object.assign(
              settings,
              await system.call<Access>("permissions/select", {
                reviewer: "user",
              }),
            );
        }
        options.serviceTier ??= settings.service_tier ?? undefined;
        if (input.resume)
          await restorePreferences(
            system,
            settings,
            options,
            history,
            selectedModel,
            input.resume.fork,
          );
        await history.saveDefaults(options.model, {
          effort: options.effort ?? settings.effort ?? undefined,
          summary: settings.reasoning_summary ?? undefined,
          tier: options.serviceTier,
          subagents: options.subagents && settings.agents?.enabled !== false,
          reviewer: settings.reviewer,
          readMemories: settings.memories?.use_memories,
        });
      } else history.meta.model = options.model;
      await input.seed?.(history);
      const identity = await installation(settings.home, options.ephemeral);
      let count = 0;
      const agent = new Agent({
        system,
        settings,
        history,
        options,
        interaction,
        plugins,
        storage: new Map(),
        grants: [],
        processes: new Map(),
        installation: identity,
        group: new AgentGroup(history.id),
        path: "/root",
        nextItem: () => "item_" + count++,
      });
      // A failed handoff must not replace the original thread or its UI.
      if (input.approvedPlan !== undefined)
        await agent.preparePlan(input.approvedPlan);
      const event = { type: "thread.started" as const, thread_id: history.id };
      history.recordEvent(event);
      plugins.emit(event);
      if (!options.side) interaction.event(event);
      if (!options.isolated && !options.noEnvironment)
        agent.state.memory = await plugins.get("memories")(agent.state);
      return agent;
    } catch (e) {
      await history?.close();
      await plugins.close();
      throw e;
    }
  }
  get shellTurnId() {
    const turn = this.#live;
    return turn?.auxiliary?.accepting && !turn.signal.aborted
      ? turn.id
      : undefined;
  }
  attachUserCommand(
    request: UserCommand,
    id: string,
    acknowledged?: Promise<void>,
  ) {
    const turn = this.#live;
    if (!turn?.auxiliary || turn.id !== id)
      throw Error("turn is no longer active");
    turn.auxiliary.add(turn, request, acknowledged);
  }
  #sampleLoop(turn: Turn, content: Content[]) {
    this.#live = turn;
    if (
      turn.options.interactive &&
      !turn.options.isolated &&
      !turn.options.noEnvironment
    )
      turn.auxiliary = new AuxiliaryCommands();
    return turn.state.plugins.get("loop")(turn, content);
  }
  async userCommand(
    request: UserCommand,
    signal: AbortSignal,
    turnId?: string,
  ) {
    return this.#run(
      signal,
      (turn) => turn.state.plugins.get("user-shell")(turn, request),
      turnId,
    );
  }
  async recap(signal: AbortSignal) {
    return this.#run(signal, (turn) => this.state.plugins.get("recap")(turn));
  }
  async preparePlan(markdown: string, path?: string) {
    if (this.#busy) throw Error("a turn is already active");
    this.#busy = true;
    try {
      return await this.state.plugins.get("approved-plan")(
        this.state,
        markdown,
        path,
      );
    } finally {
      this.#busy = false;
    }
  }
  async side(plugins?: string[]) {
    if (this.#busy) throw Error("a turn is already active");
    const { options, system, interaction } = this.state;
    if (options.side || options.isolated || !options.interactive)
      throw Error("请先返回主会话");
    return Agent.open({
      system,
      interaction,
      plugins,
      ...this.state.plugins.get("side")(this.state),
    });
  }
  static version() {
    return "cordiact " + assets.version + " (Codex " + assets.codex + " port)";
  }
  get id() {
    return this.state.history.id;
  }
  async #run<T>(
    signal: AbortSignal,
    fn: (turn: Turn) => Promise<T>,
    turnId?: string,
  ) {
    if (this.#busy) throw Error("a turn is already active");
    this.#busy = true;
    try {
      return await fn(new Turn(this.state, signal, turnId));
    } finally {
      this.#live = undefined;
      this.#busy = false;
    }
  }
  async #userInput(
    prompt: string | undefined,
    images: string[],
    signal: AbortSignal,
  ) {
    if (this.state.options.noEnvironment && images.length)
      throw Error("No execution environment is selected for this turn.");
    return resolveContent(
      this.state.system,
      this.state.options.model,
      [
        ...images.map((path) => ({ type: "localImage" as const, path })),
        ...(prompt === undefined
          ? []
          : [{ type: "text" as const, text: prompt, text_elements: [] }]),
      ],
      signal,
      this.state.settings,
    );
  }

  // No turn, model sample or skill invocation during a prompt inspection.
  async promptInput(
    prompt: string | undefined,
    images: string[],
    signal: AbortSignal,
  ) {
    return this.#run(signal, async (turn) => {
      const input = await this.#userInput(prompt, images, signal);
      turn.inspecting = true;
      try {
        await prepare(turn);
        return promptItems(turn, input);
      } finally {
        await turn.router?.close();
      }
    });
  }
  async run(
    prompt: string,
    images: string[],
    signal: AbortSignal,
    turnId?: string,
  ) {
    return this.runContent(
      (await this.#userInput(prompt || undefined, images, signal)).content,
      signal,
      turnId,
    );
  }
  async runContent(
    content: Content[],
    signal: AbortSignal,
    turnId?: string,
    explicit: SkillSelection[] = [],
  ) {
    if (!content.length && explicit.length)
      content = [text(explicit.map((item) => "$" + item.name).join(" "))];
    if (!content.length) throw Error("empty input");
    return this.#run(
      signal,
      async (turn) => {
        turn.explicitSkills = explicit;
        let result = await this.#sampleLoop(turn, content);
        const { history, settings, options } = this.state;
        let remaining = options.maxSteps;
        while (
          history.goal?.status === "active" &&
          settings.features?.goals !== false
        ) {
          signal.throwIfAborted();
          if (remaining !== undefined) remaining -= turn.steps;
          const nextOptions = { ...options, maxSteps: remaining };
          turn = new Turn({ ...this.state, options: nextOptions }, signal);
          result = await this.#sampleLoop(turn, [
            text(continuation(history.goal)),
          ]);
        }
        return result;
      },
      turnId,
    );
  }
  async guardianReview(params: import("./types.ts").Dict, signal: AbortSignal) {
    return this.#run(signal, (turn) =>
      this.state.plugins.get("recorded-review")(turn, params),
    );
  }
  async review(target: ReviewTarget, signal: AbortSignal, turnId?: string) {
    return this.#run(
      signal,
      (turn) => turn.state.plugins.get("review")(turn, target),
      turnId,
    );
  }
  async setObjective(value: string, budget: number | null) {
    if (this.#busy) throw Error("a turn is already active");
    if (this.state.settings.features?.goals === false)
      throw Error("目标功能已禁用");
    await userGoal(this.state.history, value, budget);
  }
  async goal(value: string) {
    if (this.#busy) throw Error("a turn is already active");
    if (this.state.settings.features?.goals === false)
      throw Error("目标功能已禁用");
    if (value) await userGoal(this.state.history, value);
    return this.state.history.goal;
  }
  async #resetTools() {
    forgetResponse(this.state.history);
    const { system, group, processes, storage, grants } = this.state;
    await group.close();
    this.state.group = new AgentGroup(this.id);
    // There is one transport per active root. Reap remaining PTYs, including
    // any that were still yielding when a subagent was cancelled.
    await system.call("process/close", {});
    processes.clear();
    storage.clear();
    grants.length = 0;
  }
  // Only the trusted terminal and editor invoke this, never a model tool.
  async changePermissions(
    change: PermissionChange,
    confirm?: (preview: Access) => Promise<boolean>,
    noEnvironment = !!this.state.options.noEnvironment,
  ) {
    if (this.#busy) throw Error("a turn is already active");
    if (!this.state.options.interactive)
      throw Error("requires an interactive session");
    if (this.state.options.side) throw Error("请先返回主会话切换权限");
    this.#busy = true;
    try {
      const { system, settings } = this.state;
      const preview = await system.call<Access>("permissions/preview", change);
      const { sandbox, permissions, reviewer, approval } = settings;
      if (
        noEnvironment === !!this.state.options.noEnvironment &&
        isDeepStrictEqual(preview, { sandbox, permissions, reviewer, approval })
      )
        return true;
      if (confirm && !(await confirm(preview))) return false;
      await this.#resetTools();
      // Do not cancel between the Rust commit and updating the next turn's
      // context. An invalid selection fails before modifying either side.
      const result = await system.call<Access>("permissions/select", change);
      Object.assign(settings, result);
      if (noEnvironment !== !!this.state.options.noEnvironment) {
        if (noEnvironment) {
          this.state.options.noEnvironment = true;
          await this.state.memory?.close();
          this.state.memory = undefined;
          this.state.history.excludeMemory("disabled");
        }
        await this.state.history.selectEnvironment(noEnvironment);
        this.state.options.noEnvironment = noEnvironment;
      }
      return true;
    } finally {
      this.#busy = false;
    }
  }
  async saveSettings() {
    const { history, options, settings } = this.state;
    const preferences = turnPreferences(settings, options);
    if (!preferences) return;
    await history.saveDefaults(options.model, {
      ...history.meta.conversation,
      effort: preferences.effort,
      summary: preferences.summary,
      tier: preferences.tier,
      reviewer: preferences.reviewer,
    });
    await history.flush({ type: "thread_settings", preferences });
    history.preferences = preferences;
  }
  async revert(beforeTurnId: string) {
    if (this.#busy) throw Error("a turn is already active");
    this.#busy = true;
    try {
      const prompt = await this.state.history.revert(beforeTurnId);
      await this.#resetTools();
      return prompt;
    } finally {
      this.#busy = false;
    }
  }
  async compact(signal: AbortSignal) {
    return this.#run(signal, async (turn) => {
      await beginHooks(turn, []);
      await prepare(turn);
      try {
        await compact(turn);
      } finally {
        await turn.router.close();
      }
    });
  }
  async instructionSources() {
    const { settings, options } = this.state;
    const sources: string[] = [];
    if (!options.isolated)
      await instructions(
        settings,
        settings.trusted && !options.noEnvironment
          ? await projectPath(settings.root)
          : [],
        options.noEnvironment,
        sources,
      );
    return sources;
  }
  async skills() {
    return skills(
      this.state.settings,
      this.state.settings.trusted && !this.state.options.noEnvironment
        ? await projectPath(this.state.settings.root)
        : [],
    );
  }
  async close() {
    await endHooks(this.state);
    await this.state.memory?.close();
    await this.state.group.close();
    await closeSessions(this.state);
    try {
      await this.state.plugins.close();
    } finally {
      await this.state.history.close();
    }
  }
}
