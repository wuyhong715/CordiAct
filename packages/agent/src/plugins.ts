// Cordis owns services and extension lifetimes. A repository never names a
// JS module to load. Only an explicit --plugin /absolute/path.mjs can do so.
import { Context } from "@deepseek-ai/cordis";
import { isAbsolute } from "node:path";
import { pathToFileURL } from "node:url";
import { realpath } from "node:fs/promises";
import type { Plugin, Tool, ToolMiddleware } from "@cordiact/sdk";
import type { Turn } from "./turn.ts";
import type { ThreadEvent } from "./types.ts";
import type { initialContext } from "./loop/context.ts";
import type { sample } from "./loop/model.ts";
import type { autoReview } from "./loop/guardian.ts";
import type { runTurn } from "./loop/run.ts";
import type { Definition } from "./tools/router.ts";
import type { RuntimeComposition } from "./composition.ts";
import { EventBus, type EventMap } from "./event-bus.ts";
import { CapabilityRegistry } from "./capabilities.ts";
import { ToolPipeline } from "./tools/pipeline.ts";
import {
  ApprovalLifecycle,
  type ApprovalLifecycleEvent,
  type ApprovalLifecycleStatus,
} from "./approval-lifecycle.ts";

export interface AgentEventMap extends EventMap {
  turn: ThreadEvent;
  step: {
    id: string;
    phase: "started" | "completed" | "failed";
    error?: string;
  };
  tool: {
    id: string;
    name: string;
    phase: "started" | "completed" | "failed";
    error?: string;
  };
  session: {
    id: string;
    phase: "started" | "completed" | "failed";
    error?: string;
  };
  approval: {
    id: string;
    approved: boolean;
    kind: string;
    status?: ApprovalLifecycleStatus;
    reason?: string;
  };
  llm: {
    id: string;
    phase: "started" | "completed" | "failed";
    error?: string;
  };
}
export interface AgentCapabilityMap {
  llm: typeof sample;
  systemPrompt: typeof initialContext;
  tools: ToolFactory;
}

export interface Services {
  context: typeof initialContext;
  skills: typeof import("./loop/skills.ts").skillBodies;
  sample: typeof sample;
  loop: typeof runTurn;
  guardian: typeof autoReview;
  "recorded-review": typeof import("./loop/recorded-review.ts").recordedReview;
  "user-shell": typeof import("./loop/user-shell.ts").userShell;
  "approved-plan": typeof import("./loop/approved-plan.ts").approvedPlan;
  recap: typeof import("./loop/recap.ts").recap;
  side: typeof import("./loop/side.ts").temporarySide;
  review: typeof import("./loop/review.ts").reviewTask;
  memories: typeof import("./memories/index.ts").startMemories;
}
type ToolFactory = (turn: Turn) => Definition[] | Promise<Definition[]>;
type Listener = (
  event: Readonly<Record<string, unknown>>,
) => void | Promise<void>;
export class Plugins {
  readonly #ctx = new Context();
  readonly events = new EventBus<AgentEventMap>();
  readonly capabilities = new CapabilityRegistry<AgentCapabilityMap>();
  readonly toolPipeline = new ToolPipeline();
  readonly approvals = new ApprovalLifecycle();
  readonly #ids = new Set<string>();
  readonly #tools = new Map<string, Tool>();
  readonly #listeners = new Set<Listener>();
  readonly #providers = new Map<string, ToolFactory>();
  readonly #disposers: (() => void | Promise<void>)[] = [];
  constructor() {
    this.approvals.on((event: ApprovalLifecycleEvent) => {
      this.events.emit("approval", {
        id: event.id,
        approved: event.status === "approved",
        kind: event.kind,
        status: event.status,
        ...(event.reason ? { reason: event.reason } : {}),
      });
    });
  }
  #register(id: string) {
    if (
      typeof id !== "string" ||
      !/^[a-z][a-z0-9_-]{0,63}$/.test(id) ||
      this.#ids.has(id)
    )
      throw Error("duplicate or invalid plugin " + id);
    this.#ids.add(id);
  }
  provide<K extends keyof Services>(service: K, provider: Services[K]) {
    this.#register("codex-" + service);
    this.#ctx.provide("cordiact:" + service, provider);
  }
  get<K extends keyof Services>(service: K): Services[K] {
    const entry = this.#ctx.get("cordiact:" + service);
    if (!entry) throw Error("missing service " + service);
    return entry as Services[K];
  }
  tools(id: string, factory: ToolFactory) {
    this.#register(id);
    this.#providers.set(id, factory);
  }
  async definitions(turn: Turn) {
    const groups = await Promise.all(
      [...this.#providers.entries()]
        .filter(
          ([id]) =>
            !turn.options.isolated ||
            id === "codex-dynamic" ||
            id === "codex-code-mode",
        )
        .map(async ([id, factory]) => {
          const tools = await factory(turn);
          if (
            !turn.options.noEnvironment ||
            !["codex-shell", "codex-edit", "codex-permissions"].includes(id)
          )
            return tools;
          // Keep the stable tool catalog, matching Codex. All entry points,
          // including nested Code Mode calls, go through the same guard.
          return tools.map((def) => ({
            ...def,
            run: async () => {
              throw Error(
                "No execution environment is selected for this turn.",
              );
            },
          }));
        }),
    );
    return groups.flat();
  }
  external() {
    return [...this.#tools.values()];
  }
  ids() {
    return [...this.#ids];
  }
  emit(event: ThreadEvent) {
    this.events.emit("turn", event);
    for (const listener of this.#listeners) {
      try {
        // Observers cannot delay a turn or terminate it via an unhandled
        // promise rejection. Disable a failed observer just as for a throw.
        const result = listener(structuredClone(event));
        if (result)
          void Promise.resolve(result).catch(() => {
            this.#listeners.delete(listener);
          });
      } catch {
        this.#listeners.delete(listener);
      }
    }
  }
  toolMiddleware(middleware: ToolMiddleware) {
    if (typeof middleware !== "function")
      throw Error("invalid tool middleware");
    this.#disposers.push(this.toolPipeline.useExternal(middleware));
  }
  async load(path: string) {
    if (!isAbsolute(path))
      throw Error("provide an absolute path to a trusted plugin");
    const plugin: Plugin = (
      await import(pathToFileURL(await realpath(path)).href)
    ).default;
    if (!plugin || typeof plugin.activate !== "function")
      throw Error("invalid plugin");
    this.#register(plugin.id);
    let open = true;
    const check = () => {
      if (!open) throw Error("plugin activation ended");
    };
    try {
      await plugin.activate({
        tool: (t) => {
          check();
          if (
            typeof t.name !== "string" ||
            !/^[a-z][a-z0-9_-]{0,63}$/.test(t.name) ||
            this.#tools.has(t.name) ||
            typeof t.run !== "function" ||
            t.parameters?.type !== "object"
          )
            throw Error("invalid or duplicate tool " + t.name);
          this.#tools.set(t.name, t);
        },
        onEvent: (fn) => {
          check();
          if (typeof fn !== "function") throw Error("invalid plugin listener");
          this.#listeners.add(fn);
        },
        on: (name, fn) => {
          check();
          if (
            typeof name !== "string" ||
            !/^[a-z][a-z0-9_.-]{0,63}$/.test(name) ||
            typeof fn !== "function"
          )
            throw Error("invalid plugin event listener");
          const remove = this.events.on(
            name as keyof AgentEventMap & string,
            fn as (event: AgentEventMap[keyof AgentEventMap]) => unknown,
          );
          this.#disposers.push(remove);
        },
        capability: (name, provider) => {
          check();
          this.#disposers.push(
            this.capabilities.replaceExternal(name, provider),
          );
        },
        decorateCapability: (name, decorator) => {
          check();
          if (typeof decorator !== "function")
            throw Error("invalid capability decorator");
          this.#disposers.push(
            this.capabilities.decorateExternal(name, decorator),
          );
        },
        toolMiddleware: (middleware) => {
          check();
          this.toolMiddleware(middleware);
        },
        dispose: (fn) => {
          check();
          if (typeof fn !== "function") throw Error("invalid plugin disposer");
          this.#disposers.push(fn);
        },
      });
    } finally {
      open = false;
    }
  }
  /** Apply a profile's ordered TS layers. Rust-owned capabilities are rejected
   * by RuntimeComposition before this method is called. Any partial activation
   * is reverted when composition reports failure. */
  async apply(composition: RuntimeComposition) {
    const ids = new Set(this.#ids);
    const tools = new Map(this.#tools);
    const providers = new Map(this.#providers);
    const listeners = new Set(this.#listeners);
    const disposerCount = this.#disposers.length;
    const result = await composition.apply(
      this as unknown as import("./composition.ts").CompositionTarget,
    );
    if (result.status === "failed") {
      this.#ids.clear();
      for (const id of ids) this.#ids.add(id);
      this.#tools.clear();
      for (const [id, tool] of tools) this.#tools.set(id, tool);
      this.#providers.clear();
      for (const [id, provider] of providers) this.#providers.set(id, provider);
      this.#listeners.clear();
      for (const listener of listeners) this.#listeners.add(listener);
      const cleanup = this.#disposers.splice(disposerCount).reverse();
      for (const dispose of cleanup)
        await Promise.resolve(dispose()).catch(() => undefined);
    }
    return result;
  }

  async close() {
    this.#listeners.clear();
    this.events.clear();
    this.toolPipeline.clear();
    this.approvals.clear();
    const cleanup = this.#disposers.splice(0).reverse();
    cleanup.push(() => this.#ctx.fiber.dispose());
    const errors: unknown[] = [];
    for (const dispose of cleanup) {
      try {
        await dispose();
      } catch (error) {
        errors.push(error);
      }
    }
    if (errors.length === 1) throw errors[0];
    if (errors.length)
      throw new AggregateError(errors, "plugin cleanup failed");
  }
}
