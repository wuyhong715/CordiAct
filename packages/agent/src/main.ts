// File descriptor 0 is one end of a private, duplex Unix socket pair.
// stdout and stderr are never parsed as agent messages.
import { Socket } from "node:net";
import { pathToFileURL } from "node:url";
import type {
  Plugin,
  Task,
  ExtensionManifest,
  MemoryPage,
  MemoryJob,
  TeamBoard,
  Receipt,
  Reply,
} from "@cordiact/sdk";
import { Registry } from "./registry.ts";
import { defaults } from "./builtin.ts";

const LIMIT = 1024 * 1024;
if (process.versions.node.split(".")[0] !== "26" || !process.permission)
  throw Error("CordiAct requires Node 26 with --permission");
const socket = new Socket({ fd: 0, readable: true, writable: true });
let registry: Registry | undefined;
let next = 0;
const waiting = new Map<
  string,
  { resolve: (v: unknown) => void; reject: (e: Error) => void }
>();
let current: AbortController | undefined;
function send(value: unknown) {
  const data = Buffer.from(JSON.stringify(value) + "\n");
  if (data.length > LIMIT || socket.writableLength > 2 * LIMIT)
    throw Error("Agent 消息超出上限");
  socket.write(data);
}
function request<T>(method: string, params: object): Promise<T> {
  const id = String(++next);
  if (waiting.size >= 16) throw Error("待处理请求过多");
  return new Promise<T>((resolve, reject) => {
    waiting.set(id, { resolve: (value) => resolve(value as T), reject });
    send({ jsonrpc: "2.0", id, method, params });
  });
}

interface Init {
  version: number;
  disabled?: string[];
  extensions?: { manifest: ExtensionManifest; path: string }[];
  noLoop: boolean;
}
async function initialize(init: Init) {
  if (init.version !== 1 || registry) throw Error("协议不兼容或重复初始化");
  let plugins = defaults.filter((p) => !init.disabled?.includes(p.id));
  const custom: Plugin[] = [];
  for (const { manifest, path } of init.extensions ?? []) {
    if (defaults.some((p) => p.id === manifest.id))
      throw Error("扩展不能冒用发行插件 ID");
    if (
      init.noLoop &&
      (manifest.provides.includes("loop") ||
        manifest.requires?.includes("loop"))
    )
      continue;
    const p: Plugin = (await import(pathToFileURL(path).href)).default;
    const same = (a: readonly string[] = [], b: readonly string[] = []) =>
      JSON.stringify([...a].sort()) === JSON.stringify([...b].sort());
    if (
      manifest.api !== 1 ||
      p?.id !== manifest.id ||
      !same(p.provides, manifest.provides) ||
      !same(p.requires, manifest.requires) ||
      typeof p.activate !== "function"
    )
      throw Error("扩展与静态清单不匹配");
    plugins = plugins.filter(
      (b) => !(b.provides ?? []).some((s) => manifest.provides.includes(s)),
    );
    custom.push(p);
  }
  if (init.noLoop)
    plugins = plugins.filter(
      (p) => !p.provides?.includes("loop") && !p.requires?.includes("loop"),
    );
  // A built-in that lost a dependency goes dormant. An unsatisfied external
  // declaration is an activation error and must not replace the old selection.
  for (;;) {
    const services = new Set(
      [...plugins, ...custom].flatMap((p) => p.provides ?? []),
    );
    const connected = plugins.filter(
      (p) => !p.requires?.some((key) => !services.has(key)),
    );
    if (connected.length === plugins.length) break;
    plugins = connected;
  }
  registry = await Registry.assemble([...plugins, ...custom]);
  return { version: 1, ...registry.catalog() };
}
async function handle(frame: Record<string, unknown>) {
  if (frame.jsonrpc !== "2.0") throw Error("协议版本错误");
  if (frame.method === "turn.cancel") {
    current?.abort();
    return;
  }
  if (frame.method === "agent.dispose") {
    current?.abort();
    await registry?.dispose();
    socket.end();
    return;
  }
  const id = frame.id;
  if (typeof id !== "string") throw Error("消息缺少 ID");
  if (!frame.method) {
    const pending = waiting.get(id);
    if (!pending) throw Error("响应没有对应的请求");
    waiting.delete(id);
    if (frame.error)
      pending.reject(Error((frame.error as { message: string }).message));
    else pending.resolve(frame.result);
    return;
  }
  try {
    if (frame.method === "agent.initialize") {
      const result = await initialize(frame.params as Init);
      send({ jsonrpc: "2.0", id, result });
      return;
    }
    if (frame.method === "memory.compile" && registry && !current) {
      const job = frame.params as MemoryJob;
      const abort = (current = new AbortController());
      try {
        const result = await registry.distill(
          job,
          (phase, instructions, content) => {
            abort.signal.throwIfAborted();
            if (current !== abort) throw Error("记忆任务已经结束");
            return request<string>("memory.generate", {
              turn: job.source.turn,
              phase,
              instructions,
              content,
            });
          },
        );
        send({ jsonrpc: "2.0", id, result });
      } finally {
        current = undefined;
      }
      return;
    }
    if (frame.method !== "turn.start" || !registry || current)
      throw Error("Agent 未就绪或已占用");
    const task = frame.params as Task;
    if (
      !task ||
      typeof task.id !== "string" ||
      typeof task.prompt !== "string" ||
      !Array.isArray(task.history) ||
      !Array.isArray(task.mcp) ||
      !["plan", "code"].includes(task.mode)
    )
      throw Error("任务参数无效");
    const abort = (current = new AbortController());
    try {
      const run = async <T>(method: string, params: object) => {
        abort.signal.throwIfAborted();
        if (current !== abort) throw Error("回合已经结束");
        return request<T>(method, { turn: task.id, ...params });
      };
      const answer = await registry.run(
        task,
        {
          perform: (key, operation) =>
            run<Receipt>("operation.propose", { key, operation }),
          request: (input) => run<Reply>("model.request", { input }),
          manageMemory: () => run<MemoryPage>("memory.manage", {}),
          stageMemory: (effect) => run<void>("memory.stage", { effect }),
          coordinate: (op) => run<TeamBoard | null>("team.request", { op }),
          progress: (text, kind) => run<void>("turn.progress", { text, kind }),
        },
        abort.signal,
      );
      send({ jsonrpc: "2.0", id, result: { answer } });
    } finally {
      current = undefined;
    }
  } catch (error) {
    send({
      jsonrpc: "2.0",
      id,
      error: { code: -32000, message: String(error).slice(0, 2000) },
    });
  }
}

let partial = Buffer.alloc(0);
socket.on("data", (chunk: Buffer) => {
  let start = 0;
  while (start < chunk.length) {
    const end = chunk.indexOf(10, start);
    const piece = chunk.subarray(start, end < 0 ? chunk.length : end);
    if (partial.length + piece.length >= LIMIT) {
      socket.destroy();
      return;
    }
    partial = Buffer.concat([partial, piece]);
    if (end < 0) return;
    try {
      const msg = JSON.parse(
        new TextDecoder("utf-8", { fatal: true }).decode(partial),
      );
      void handle(msg).catch(() => socket.destroy());
    } catch {
      socket.destroy();
      return;
    }
    partial = Buffer.alloc(0);
    start = end + 1;
  }
});
socket.on("error", () => socket.destroy());
socket.on("close", () => process.exit(0));
