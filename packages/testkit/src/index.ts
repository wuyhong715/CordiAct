import type {
  Action,
  Activation,
  Around,
  Loop,
  MemoryJob,
  GenerateMemory,
  Operation,
  Plugin,
  Receipt,
  Reply,
  Request,
  Services,
  Task,
  Tool,
  Turn,
} from "@cordiact/sdk";

export interface Fixtures {
  task?: Partial<Task>;
  perform?: (op: Operation, key: string) => Promise<Receipt> | Receipt;
  model?: (input: Request) => Promise<Reply> | Reply;
  services?: Partial<Services>;
  manageMemory?: Turn["manageMemory"];
  stageMemory?: Turn["stageMemory"];
  coordinate?: Turn["coordinate"];
}
/** Exercise an independently built plugin with deterministic host services.
 * No file, network, process, account or actual approval service is provided. */
export async function harness(plugin: Plugin, fixtures: Fixtures = {}) {
  const actions = new Map<string, Action>();
  const tools = new Map<string, Tool>();
  const services: Partial<Services> = { ...fixtures.services };
  const hooks: Around[] = [];
  const cleanups: (() => void | Promise<void>)[] = [];
  const operations: { key: string; operation: Operation }[] = [];
  const progress: string[] = [];
  const controller = new AbortController();
  const activation: Activation = {
    provide(key, fn) {
      services[key] = fn;
    },
    get<K extends keyof Services>(key: K): Services[K] {
      const value = services[key];
      if (!value) throw Error(`Missing service ${key}`);
      return value;
    },
    around(hook) {
      hooks.push(hook);
    },
    action(a) {
      actions.set(a.id, a);
    },
    tool(t) {
      tools.set(t.name, t);
    },
    onDispose(fn) {
      cleanups.push(fn);
    },
  };
  const dispose = async () => {
    controller.abort();
    for (const fn of cleanups.splice(0).reverse()) await fn();
    actions.clear();
    tools.clear();
  };
  try {
    await plugin.activate(activation);
  } catch (e) {
    await dispose();
    throw e;
  }
  const turn: Turn = {
    id: "fixture",
    prompt: "",
    mode: "plan",
    model: "",
    provider: "offline",
    history: [],
    maxSteps: 8,
    mcp: [],
    ...fixtures.task,
    signal: controller.signal,
    async perform(key, operation) {
      controller.signal.throwIfAborted();
      operations.push({ key, operation });
      return (
        fixtures.perform?.(operation, key) ?? {
          id: key,
          status: "denied",
          value: {},
          error: "Not configured in fixture",
        }
      );
    },
    async manageMemory() {
      if (!fixtures.manageMemory) throw Error("No memory fixture");
      return fixtures.manageMemory();
    },
    async stageMemory(effect) {
      if (!fixtures.stageMemory) throw Error("No memory effect fixture");
      await fixtures.stageMemory(effect);
    },
    async coordinate(op) {
      if (!fixtures.coordinate) throw Error("No team fixture");
      return fixtures.coordinate(op);
    },
    async request(input) {
      if (!fixtures.model) throw Error("No model fixture");
      return fixtures.model(input);
    },
    async progress(text) {
      progress.push(text);
    },
    tools: () => [...tools.values()],
    async dispatch(call) {
      const tool = tools.get(call.name);
      if (!tool) throw Error("Missing tool");
      return JSON.stringify(
        await tool.run(turn, JSON.parse(call.arguments), call.id),
      );
    },
  };
  return {
    actions,
    operations,
    progress,
    dispose,
    /** Exercise an independent memory worker with a scripted model. */
    async distill(job: MemoryJob, model: GenerateMemory) {
      controller.signal.throwIfAborted();
      if (!services.memory) throw Error("No memory service");
      let calls = 0;
      const result = await services.memory(
        job,
        (phase, instructions, content) => {
          controller.signal.throwIfAborted();
          if (phase !== (["extract", "merge"] as const)[calls++])
            throw Error("Unexpected memory phase");
          return model(phase, instructions, content);
        },
      );
      if (!calls || (calls !== 2 && result.writes.length))
        throw Error("Incomplete memory job");
      return result;
    },
    async run(action?: string) {
      controller.signal.throwIfAborted();
      const run = action ? actions.get(action)?.run : services.loop;
      if (!run) throw Error("No such action or loop");
      return hooks.reduceRight<Loop>(
        (next, hook) => (t) => hook(t, next),
        run,
      )({ ...turn, action: action ?? turn.action });
    },
  };
}
