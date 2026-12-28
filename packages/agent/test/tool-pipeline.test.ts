import { describe, expect, it } from "vitest";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { Plugins } from "../src/plugins.ts";
import { ToolPipeline, type ToolCallContext } from "../src/tools/pipeline.ts";

const context = {
  turn: undefined,
  call: {
    name: "echo",
    input: { value: "ok" },
    callId: "call-1",
    nested: false,
  },
  invocation: {
    signal: new AbortController().signal,
    callId: "call-1",
    nested: false,
  },
  threadId: "thread-1",
  cwd: "/workspace",
  sandbox: "read-only" as const,
  signal: new AbortController().signal,
} as unknown as ToolCallContext;

const terminal = async () => ({ output: "done", value: 42 });

describe("tool pipeline", () => {
  it("runs the terminal unchanged when no middleware is registered", async () => {
    const pipeline = new ToolPipeline();
    await expect(pipeline.execute(context, terminal)).resolves.toEqual({
      output: "done",
      value: 42,
    });
  });

  it("composes middleware in registration order and disposes it", async () => {
    const pipeline = new ToolPipeline();
    const order: string[] = [];
    const removeA = pipeline.use(async (_context, next) => {
      order.push("a:before");
      const result = await next();
      order.push("a:after");
      return result;
    });
    pipeline.use(async (_context, next) => {
      order.push("b:before");
      const result = await next();
      order.push("b:after");
      return result;
    });
    await pipeline.execute(context, terminal);
    expect(order).toEqual(["a:before", "b:before", "b:after", "a:after"]);
    removeA();
    order.length = 0;
    await pipeline.execute(context, terminal);
    expect(order).toEqual(["b:before", "b:after"]);
  });

  it("supports short circuit results and propagates middleware errors", async () => {
    const pipeline = new ToolPipeline();
    let called = false;
    pipeline.use(async () => ({ output: "blocked", failed: true }));
    await expect(
      pipeline.execute(context, async () => {
        called = true;
        return { output: "unreachable" };
      }),
    ).resolves.toEqual({ output: "blocked", failed: true });
    expect(called).toBe(false);

    const failing = new ToolPipeline();
    failing.use(async () => {
      throw Error("middleware failed");
    });
    await expect(failing.execute(context, terminal)).rejects.toThrow(
      "middleware failed",
    );
  });

  it("accepts middleware through plugin activation and removes it on close", async () => {
    const plugins = new Plugins();
    const directory = await mkdtemp(join(tmpdir(), "cordiact-tool-pipeline-"));
    const path = join(directory, "plugin.mjs");
    await writeFile(
      path,
      `export default { id: "pipeline-test", activate(activation) {
        activation.toolMiddleware(async (_context, next) => {
          const result = await next();
          return { ...result, output: String(result.output) + "!" };
        });
      } };
`,
    );
    try {
      await plugins.load(path);
      await expect(
        plugins.toolPipeline.execute(context, terminal),
      ).resolves.toEqual({
        output: "done!",
        value: 42,
      });
      await plugins.close();
      await expect(
        plugins.toolPipeline.execute(context, terminal),
      ).resolves.toEqual({
        output: "done",
        value: 42,
      });
    } finally {
      await rm(directory, { recursive: true, force: true });
    }
  });
});
