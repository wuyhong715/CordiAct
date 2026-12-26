import { Context } from "@deepseek-ai/cordis";
import type {
  Action,
  MemoryJob,
  GenerateMemory,
  Activation,
  Around,
  Loop,
  Plugin,
  Services,
  Tool,
  Turn,
  Task,
  Receipt,
  Operation,
  Request,
  Reply,
  ToolSpec,
} from "@cordiact/sdk";

type Service = keyof Services;
const name = /^[a-z][a-z0-9_-]{0,47}$/;
export interface Bridge {
  perform(key: string, operation: Operation): Promise<Receipt>;
  request(input: Request): Promise<Reply>;
  manageMemory?: Turn["manageMemory"];
  stageMemory?: Turn["stageMemory"];
  coordinate?: Turn["coordinate"];
  progress(text: string, kind: "progress" | "plan"): Promise<void>;
}
function order(plugins: readonly Plugin[]): Plugin[] {
  const providers = new Map<Service, Plugin>();
  const ids = new Set<string>();
  for (const p of plugins) {
    if (!name.test(p.id) || ids.has(p.id))
      throw Error(`插件名称无效或重复：${p.id}`);
    ids.add(p.id);
    for (const service of p.provides ?? []) {
      if (providers.has(service)) throw Error(`重复的服务：${service}`);
      providers.set(service, p);
    }
  }
  const ordered: Plugin[] = [];
  const visiting = new Set<Plugin>();
  function add(p: Plugin) {
    if (ordered.includes(p)) return;
    if (visiting.has(p)) throw Error(`循环依赖：${p.id}`);
    visiting.add(p);
    for (const key of p.requires ?? []) {
      const provider = providers.get(key);
      if (!provider) throw Error(`${p.id} 缺少服务 ${key}`);
      add(provider);
    }
    visiting.delete(p);
    ordered.push(p);
  }
  plugins.forEach(add);
  return ordered;
}

export class Registry {
  readonly #ctx = new Context();
  readonly #actions = new Map<string, Action>();
  readonly #tools = new Map<string, Tool>();
  readonly #ids: string[] = [];
  readonly #services: Service[] = [];
  readonly #hooks = new Set<Around>();
  static async assemble(plugins: readonly Plugin[]) {
    const registry = new Registry();
    try {
      for (const plugin of order(plugins)) await registry.#activate(plugin);
      return registry;
    } catch (error) {
      await registry.dispose();
      throw error;
    }
  }
  async #activate(p: Plugin) {
    const ctx = this.#ctx;
    const pending = new Set(p.provides);
    let active = true;
    const registering = () => {
      if (!active) throw Error("激活已结束");
    };
    const register = <T>(map: Map<string, T>, key: string, item: T) => {
      registering();
      if (!name.test(key) || map.has(key))
        throw Error(`入口无效或重复：${key}`);
      map.set(key, item);
      ctx.effect(() => () => {
        map.delete(key);
      });
    };
    const api: Activation = {
      provide(key, impl) {
        registering();
        if (!pending.delete(key) || typeof impl !== "function")
          throw Error(`无效服务：${key}`);
        ctx.provide(`cordiact:${key}`, impl);
      },
      get(key) {
        if (!p.requires?.includes(key)) throw Error(`未声明依赖：${key}`);
        return ctx.get(`cordiact:${key}`);
      },
      around: (hook) => {
        registering();
        if (typeof hook !== "function" || this.#hooks.has(hook))
          throw Error("回合钩子无效或重复");
        this.#hooks.add(hook);
        ctx.effect(() => () => {
          this.#hooks.delete(hook);
        });
      },
      action: (a) => {
        const service = ["memory", "remember", "forget", "memories"].includes(
          a.id,
        )
          ? "memory"
          : a.id === "team"
            ? "team"
            : null;
        if (service && !p.provides?.includes(service))
          throw Error("该动作须由对应服务提供 " + service);
        if (
          typeof a.run !== "function" ||
          !a.title?.trim() ||
          typeof a.description !== "string"
        )
          throw Error("动作定义无效");
        register(this.#actions, a.id, a);
      },
      tool: (t) => {
        if (
          typeof t.run !== "function" ||
          !t.description?.trim() ||
          t.parameters?.type !== "object" ||
          ![
            "read",
            "write",
            "command",
            "model",
            "mcp",
            "memory",
            "team",
          ].includes(t.capability)
        )
          throw Error("工具定义无效");
        register(this.#tools, t.name, t);
      },
      onDispose(fn) {
        registering();
        ctx.effect(() => fn);
      },
    };
    try {
      await p.activate(api);
    } finally {
      active = false;
    }
    if (pending.size) throw Error(`未提供声明的服务：${[...pending]}`);
    this.#ids.push(p.id);
    this.#services.push(...(p.provides ?? []));
  }
  catalog() {
    return {
      plugins: [...this.#ids],
      services: [...this.#services],
      actions: [...this.#actions.values()].map(
        ({ id, title, description }) => ({ id, title, description }),
      ),
      tools: [...this.#tools.keys()],
      loop: Boolean(this.#ctx.get("cordiact:loop")),
    };
  }
  async distill(job: MemoryJob, generate: GenerateMemory) {
    const service = this.#ctx.get("cordiact:memory") as
      Services["memory"] | undefined;
    if (!service) throw Error("没有记忆生成服务");
    return service(job, generate);
  }
  async run(task: Task, bridge: Bridge, signal: AbortSignal) {
    const allowed = new Map(
      [...this.#tools].filter(
        ([, t]) =>
          (task.mode === "code" || t.capability === "read") &&
          (!task.capabilities || task.capabilities.includes(t.capability)),
      ),
    );
    if (task.mcp.some((t) => allowed.has(t.name)))
      throw Error("MCP 与插件工具重名");
    const specs = (): ToolSpec[] =>
      [...allowed.values()].map(({ name, description, parameters }) => ({
        name,
        description,
        parameters,
      }));
    const turn: Turn = {
      ...task,
      signal,
      perform: (key, op) => bridge.perform(key, op),
      request: (input) => bridge.request(input),
      async manageMemory() {
        if (!bridge.manageMemory) throw Error("未提供记忆管理");
        return bridge.manageMemory();
      },
      async stageMemory(effect) {
        if (!bridge.stageMemory) throw Error("未提供记忆写入");
        await bridge.stageMemory(effect);
      },
      async coordinate(op) {
        if (!bridge.coordinate) throw Error("未提供团队服务");
        return bridge.coordinate(op);
      },
      progress: (text, kind = "progress") => bridge.progress(text, kind),
      tools: () => [...specs(), ...task.mcp],
      async dispatch(call) {
        const args = JSON.parse(call.arguments);
        if (!args || typeof args !== "object" || Array.isArray(args))
          throw Error("工具参数必须是对象");
        const tool = allowed.get(call.name);
        if (tool) return JSON.stringify(await tool.run(turn, args, call.id));
        const mcp = task.mcp.find((t) => t.name === call.name);
        if (mcp && task.mode === "code") {
          return JSON.stringify(
            await turn.perform(call.id, {
              kind: "mcp",
              server: "local",
              tool: mcp.name,
              arguments: args,
            }),
          );
        }
        throw Error(`工具不可用：${call.name}`);
      },
    };
    const run = task.action
      ? this.#actions.get(task.action)?.run
      : (this.#ctx.get("cordiact:loop") as Services["loop"] | undefined);
    if (!run) throw Error("缺少循环服务或动作已停用");
    const invoke = [...this.#hooks].reduceRight<Loop>(
      (next, hook) => (t) => hook(t, next),
      run,
    );
    const text = await invoke(turn);
    if (typeof text !== "string" || !text.trim())
      throw Error("插件没有返回文字结果");
    return text;
  }
  async dispose() {
    await this.#ctx.fiber.dispose();
  }
}
