// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/tools/
// router.rs, parallel.rs, and orchestrator.rs (Apache-2.0).
import { toolHook } from "../hooks/runtime.ts";
import { directSpec } from "../assets.ts";
import { searchTools, namespaceDescription } from "./search.ts";
import { receipt } from "../loop/history.ts";
import type { Turn } from "../turn.ts";
import type { ToolCallContext } from "./pipeline.ts";
import {
  object,
  string,
  errorText,
  type Call,
  type Dict,
  type InputItem,
  type ToolResult,
  type ToolSpec,
} from "../types.ts";

export interface Outcome {
  output: ToolResult;
  value?: unknown;
  failed?: boolean;
}
export interface Invocation {
  signal: AbortSignal;
  callId: string;
  nested: boolean;
}
export interface Definition {
  spec: ToolSpec;
  parallel?: boolean;
  code?: boolean;
  namespace?: string;
  namespaceDescription?: string;
  hidden?: boolean;
  deferred?: boolean;
  run: (input: unknown, invocation: Invocation) => Promise<Outcome>;
  dispose?: () => void | Promise<void>;
}

// Consecutive readers may overlap. A queued writer forms a barrier for every
// later call, including nested calls dispatched from independent code cells.
export class Lane {
  #tail: Promise<void> = Promise.resolve();
  #readers: Promise<void>[] = [];
  schedule<T>(parallel: boolean, fn: () => Promise<T>): Promise<T> {
    if (!parallel || this.#readers.length >= 8) {
      this.#tail = Promise.all([this.#tail, ...this.#readers]).then(() => {});
      this.#readers = [];
    }
    const run = this.#tail.then(fn);
    const done = run.then(
      () => {},
      () => {},
    );
    if (parallel) this.#readers.push(done);
    else this.#tail = done;
    return run;
  }
}
export function functionSpec(
  name: string,
  description: string,
  properties: Dict,
  required: string[],
): ToolSpec {
  return {
    type: "function",
    name,
    description,
    strict: false,
    parameters: {
      type: "object",
      properties,
      required,
      additionalProperties: false,
    },
  };
}
export class Router {
  readonly turn: Turn;
  readonly #all = new Map<string, Definition>();
  readonly #nested = new Map<string, Definition>();
  readonly #lane = new Lane();
  constructor(turn: Turn, definitions: Definition[]) {
    this.turn = turn;
    for (const def of definitions) {
      if (
        !turn.code &&
        turn.model.supports_search_tool === false &&
        def.deferred
      ) {
        const spec = { ...def.spec };
        delete spec.defer_loading;
        this.register({ ...def, spec, deferred: false });
      } else this.register(def);
    }
    if (turn.options.isolated || turn.options.noEnvironment) return;
    for (const external of turn.state.plugins.external()) {
      this.register({
        spec: {
          type: "function",
          name: external.name,
          description: external.description,
          parameters: external.parameters,
          strict: false,
        },
        parallel: external.readOnly === true,
        run: async (input, inv) => {
          const result = await external.run(object(input), {
            threadId: turn.history.id,
            cwd: turn.settings.root,
            sandbox: turn.settings.sandbox,
            signal: inv.signal,
          });
          return {
            output:
              typeof result === "string" ? result : JSON.stringify(result),
            value: result,
          };
        },
      });
    }
  }
  register(def: Definition) {
    const name = def.spec.name;
    const key = def.namespace ? def.namespace + "." + name : name;
    if (!key || this.#all.has(key)) throw Error("duplicate tool " + key);
    this.#all.set(key, def);
    if (this.turn.code && !def.code && !def.hidden && name) {
      const nested = def.namespace ? def.namespace + "__" + name : name;
      if (this.#nested.has(nested))
        throw Error("duplicate code mode tool " + nested);
      this.#nested.set(nested, def);
    }
  }
  describe(name: string) {
    for (const def of this.#all.values())
      if (def.namespace === name && def.namespaceDescription !== undefined)
        return def.namespaceDescription;
    return namespaceDescription(name);
  }
  nestedSpecs(includeDeferred = false): ToolSpec[] {
    const items = [...this.#nested].flatMap(([name, d]) =>
      d.deferred && !includeDeferred ? [] : [{ ...d.spec, name }],
    );
    return includeDeferred
      ? items.sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0))
      : items;
  }
  deferred() {
    return [...this.#all.values()].filter((d) => d.deferred && !d.hidden);
  }
  specs(): ToolSpec[] {
    if (this.turn.code) {
      const namespaces = new Map<string, ToolSpec>();
      for (const def of this.#all.values()) {
        if (!def.code || !def.namespace || def.hidden || def.deferred) continue;
        const ns = def.namespace;
        if (!namespaces.has(ns)) {
          const desc = this.describe(ns);
          namespaces.set(ns, {
            type: "namespace",
            name: ns,
            description: desc,
            tools: [],
          });
        }
        const spec = structuredClone(def.spec);
        if (spec.name === "exec")
          spec.description = this.#codeDescription(spec.description ?? "");
        namespaces.get(ns)!.tools!.push(spec);
      }
      return [...namespaces.values()];
    }
    // Eager namespaces (currently Memories) stay grouped on the wire.
    const tools: ToolSpec[] = [];
    const grouped = new Map<string, ToolSpec>();
    for (const def of this.#all.values()) {
      if (def.code || def.hidden || def.deferred) continue;
      if (!def.namespace) {
        tools.push(def.spec);
        continue;
      }
      const ns = def.namespace;
      if (!grouped.has(ns)) {
        const group = {
          type: "namespace",
          name: ns,
          description: this.describe(ns),
          tools: [],
        };
        grouped.set(ns, group);
        tools.push(group);
      }
      grouped.get(ns)!.tools!.push(def.spec);
    }
    // The fallback model has no deferred search. Its input tool precedes
    // view_image and the v1 agent namespace uses stable alphabetical order.
    if (this.turn.model.synthetic) {
      const ask = tools.findIndex((t) => t.name === "message_user");
      const view = tools.findIndex((t) => t.name === "view_image");
      if (ask > view && view >= 0)
        tools.splice(view, 0, ...tools.splice(ask, 1));
      grouped
        .get("multi_agent_v1")
        ?.tools?.sort((a, b) => (a.name ?? "").localeCompare(b.name ?? ""));
    }
    if (this.deferred().length) tools.push(directSpec("tool_search"));
    const mode =
      this.turn.options.search ?? this.turn.settings.web_search ?? "cached";
    if (!this.turn.options.isolated && mode !== "disabled") {
      const search = directSpec("web_search");
      if (this.turn.model.web_search_tool_type === "text")
        delete search.search_content_types;
      const c = this.turn.settings.search_options;
      const access =
        mode === "cached" && this.turn.settings.sandbox === "danger-full-access"
          ? "live"
          : mode;
      tools.push({
        ...search,
        external_web_access: access !== "cached",
        ...(access === "indexed" ? { indexed_web_access: true } : {}),
        ...(c?.filters?.allowed_domains
          ? { filters: { allowed_domains: c.filters.allowed_domains } }
          : {}),
        ...(c?.user_location
          ? { user_location: { ...c.user_location, type: "approximate" } }
          : {}),
        ...(c?.search_context_size
          ? { search_context_size: c.search_context_size }
          : {}),
      });
    }
    return tools;
  }
  #codeDescription(original: string) {
    const specs = this.nestedSpecs();
    const byName = new Map(specs.map((s) => [s.name, s]));
    const parts = original.split(/(?=^### `)/m);
    const intro = parts
      .shift()!
      .replace(
        "fresh V8 isolate",
        "fresh, isolated QuickJS WebAssembly runtime",
      );
    const blocks: string[] = [];
    for (const part of parts) {
      const name = part.match(/^### `([^`]+)`/)?.[1];
      if (name && byName.delete(name)) {
        const block =
          name === "clock__curr_time" || !byName.has("clock__curr_time")
            ? part.replace(/\n+## clock\n[\s\S]*$/, "")
            : part;
        blocks.push(block);
      }
    }
    for (const [name, spec] of byName)
      blocks.push(
        "### `" +
          name +
          "`\n" +
          spec.description +
          "\nInput schema: " +
          JSON.stringify(spec.parameters) +
          "\n",
      );
    return (intro + blocks.join("")).trimEnd();
  }
  async nested(
    name: string,
    input: unknown,
    callId: string,
    signal: AbortSignal,
  ) {
    const def = this.#nested.get(name);
    if (!def) throw Error("unsupported call: " + name);
    const result = await this.#invoke(def, input, {
      signal,
      callId,
      nested: true,
    });
    if (result.failed)
      throw Error(
        typeof result.output === "string" ? result.output : "tool failed",
      );
    return result.value ?? result.output;
  }
  #invoke(def: Definition, input: unknown, inv: Invocation): Promise<Outcome> {
    const fn = () => {
      inv.signal.throwIfAborted();
      if (this.turn.reviewBlock) throw Error(this.turn.reviewBlock);
      return def.code
        ? def.run(input, inv)
        : toolHook(this.turn, def, input, inv);
    };
    const context: ToolCallContext = {
      turn: this.turn,
      call: {
        name: def.namespace
          ? def.namespace + "." + (def.spec.name ?? "")
          : (def.spec.name ?? ""),
        input,
        callId: inv.callId,
        nested: inv.nested,
      },
      invocation: inv,
      threadId: this.turn.history.id,
      cwd: this.turn.settings.root,
      sandbox: this.turn.settings.sandbox,
      signal: inv.signal,
    };
    const execute = () =>
      this.turn.state.plugins.toolPipeline.execute(context, fn);
    // An orchestration cell awaits its own nested calls. It must not hold the lane.
    if (def.code) return execute();
    return this.#lane.schedule(def.parallel === true, execute);
  }
  async #one(call: Call): Promise<InputItem> {
    if (call.type === "tool_search_call") {
      this.turn.item("item.completed", {
        id: this.turn.next(),
        type: "tool_call",
        tool: "tool_search",
      });
      let tools: ToolSpec[] = [];
      if (call.execution === "client") {
        try {
          tools = searchTools(call.arguments, this.deferred());
        } catch (e) {
          this.turn.ui.notice(errorText(e));
        }
      }
      return receipt(call.type, call.call_id, tools);
    }
    const name = call.namespace ? call.namespace + "." + call.name : call.name;
    const def = this.#all.get(name);
    let output: ToolResult;
    try {
      if (
        !def ||
        !!def.code !== this.turn.code ||
        def.hidden ||
        (call.type === "custom_tool_call") !== (def.spec.type === "custom")
      ) {
        this.turn.item("item.completed", {
          id: this.turn.next(),
          type: "tool_call",
          tool: call.name,
        });
        throw Error("unsupported call: " + name);
      }
      const raw =
        call.type === "custom_tool_call"
          ? string(call.input)
          : object(JSON.parse(string(call.arguments)));
      output = (
        await this.#invoke(def, raw, {
          signal: this.turn.signal,
          callId: call.call_id,
          nested: false,
        })
      ).output;
    } catch (e) {
      this.turn.signal.throwIfAborted();
      output = errorText(e).slice(0, 16_384);
    }
    return receipt(call.type, call.call_id, output);
  }
  async dispatch(calls: Call[]): Promise<InputItem[]> {
    // Preserve model order even if parallel readers finish out of order.
    if (this.turn.code || !this.turn.model.supports_parallel_tool_calls) {
      const result = [];
      for (const call of calls) result.push(await this.#one(call));
      return result;
    }
    return Promise.all(calls.map((call) => this.#one(call)));
  }
  async close() {
    for (const def of this.#all.values()) await def.dispose?.();
  }
}
