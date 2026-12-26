import { expect, test } from "vitest";
import type { Plugin, Task, Receipt } from "@cordiact/sdk";
import { Registry, type Bridge } from "../src/registry.ts";
import { defaults } from "../src/builtin.ts";
import { harness } from "@cordiact/testkit";
import first from "../../../examples/test-first/index.ts";

const task: Task = {
  id: "1",
  prompt: "explain",
  mode: "plan",
  provider: "api",
  model: "test",
  maxSteps: 3,
  history: [],
  mcp: [],
};
const run = (registry: Registry, bridge: Bridge) =>
  registry.run(task, bridge, new AbortController().signal);
test("resolves services by name, enforces plan, and returns tool output in order", async () => {
  const r = await Registry.assemble(defaults);
  let requests = 0;
  const bridge: Bridge = {
    async progress() {},
    async perform(key, op) {
      expect(op.kind).toBe("list");
      return { id: key, status: "ok", value: { entries: ["lib/"] } };
    },
    async request(input) {
      expect(input.tools.map((t) => t.name)).toEqual([
        "list_files",
        "read_file",
        "search",
      ]);
      if (!requests++)
        return {
          step: "1",
          text: "",
          calls: [
            {
              id: "1",
              name: "list_files",
              arguments: '{"path":".","offset":0}',
            },
          ],
        };
      expect(input.messages.at(-1)).toMatchObject({
        role: "tool",
        id: "1",
        content: expect.stringContaining("lib/"),
      });
      return { step: "2", text: "done", calls: [] };
    },
  };
  expect(await run(r, bridge)).toBe("done");
  await r.dispose();
  expect(r.catalog().actions).toHaveLength(0);
});

test("refuses invalid service graphs before initialization", async () => {
  let started = false;
  const p: Plugin = {
    id: "a",
    provides: ["loop"],
    requires: ["context"],
    activate() {
      started = true;
    },
  };
  await expect(Registry.assemble([p])).rejects.toThrow(/缺少/);
  await expect(Registry.assemble([p, p])).rejects.toThrow(/重复/);
  await expect(
    Registry.assemble([
      p,
      { id: "b", provides: ["context"], requires: ["loop"], activate() {} },
    ]),
  ).rejects.toThrow(/循环依赖/);
  expect(started).toBe(false);
});
test("rolls back failed activation", async () => {
  const disposed: string[] = [];
  await expect(
    Registry.assemble(
      ["a", "b"].map((id) => ({
        id,
        activate(ctx) {
          ctx.onDispose(() => {
            disposed.push(id);
          });
          if (id === "b") throw Error("fail");
        },
      })),
    ),
  ).rejects.toThrow("fail");
  expect(disposed).toEqual(["b", "a"]);
});
test("a third-party loop can run without the official agent and stops on refusal", async () => {
  const h = await harness(first, {
    task: { mode: "code" },
    perform: (op, id): Receipt => {
      if (op.kind === "read")
        return {
          id,
          status: "ok",
          value: {
            text: "def records(source):\n    return source.splitlines()\n",
            revision: "a",
          },
        };
      if (op.kind === "list")
        return { id, status: "ok", value: { entries: [] } };
      return { id, status: "denied", value: {}, error: "no" };
    },
  });
  expect(await h.run()).toBe("no");
  expect(h.operations.map((i) => i.operation.kind)).toEqual([
    "read",
    "list",
    "create",
  ]);
  await h.dispose();
  expect(h.actions.size).toBe(0);
});

test("phone actions are offline, explicit and restricted to advertised CordiHost names", async () => {
  const registry = await Registry.assemble(defaults);
  const mcp = [
    {
      name: "android_ls",
      description: "List a folder",
      parameters: {
        type: "object",
        properties: { remote: { type: "string" } },
      },
    },
  ];
  const calls: string[] = [];
  const bridge: Bridge = {
    async perform(key, op) {
      if (op.kind !== "mcp") throw Error("unexpected operation");
      calls.push(op.tool);
      expect(op.arguments).toEqual({ remote: "d1" });
      return {
        id: key,
        status: "ok",
        value: { content: [{ type: "text", text: "page one" }] },
      };
    },
    async request() {
      throw Error("no model allowed");
    },
    async progress() {},
  };
  const run = (prompt: string, mode: "plan" | "code" = "code") =>
    registry.run(
      { ...task, provider: "offline", mcp, mode, action: "phone", prompt },
      bridge,
      new AbortController().signal,
    );
  expect(await run("")).toContain("/phone ls");
  expect(await run("dirs")).toContain("未知");
  expect(await run("ls []")).toContain("JSON");
  expect(await run("ls", "plan")).toContain("/cordihost");
  expect(calls).toEqual([]);
  expect(await run('ls {"remote":"d1"}')).toContain("page one");
  expect(calls).toEqual(["android_ls"]);
  await registry.dispose();
});
