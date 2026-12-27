import { expect, test } from "vitest";
import type { Operation, Plugin, Task, Receipt } from "@cordiact/sdk";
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

test("run preserves the requested boundary and reports published files", async () => {
  const registry = await Registry.assemble(defaults);
  const commands: Operation[] = [];
  const bridge: Bridge = {
    async progress() {},
    async request() {
      throw Error("local command unexpectedly called a model");
    },
    async perform(id, op) {
      commands.push(op);
      return {
        id,
        status: "ok",
        value: {
          exit_code: 0,
          sandbox: "workspace-write",
          written: ["out.txt"],
          omitted_inputs: 2,
        },
      };
    },
  };
  const submit = (prompt: string) =>
    registry.run(
      { ...task, provider: "offline", mode: "code", action: "run", prompt },
      bridge,
      new AbortController().signal,
    );
  for (const invalid of ["--host", "--read-only", "--everywhere echo go", ""]) {
    expect(await submit(invalid)).toContain("用法");
  }
  const script = "printf ok > out.txt";
  expect(await submit(script)).toContain("已回写  out.txt");
  expect(await submit("--workspace " + script)).toContain("workspace-write");
  await submit("--read-only cat out.txt");
  await submit("--host git status");
  const base = { kind: "command", program: "/bin/sh", args: ["-c", script] };
  expect(commands).toEqual([
    base,
    { ...base, scope: "workspace" },
    { ...base, scope: "read-only", args: ["-c", "cat out.txt"] },
    {
      ...base,
      scope: "host",
      args: ["-c", "git status"],
      justification: expect.stringContaining("本机"),
    },
  ]);
  await registry.dispose();
});

test("the coding loop validates scopes and stops at the first denied proposal", async () => {
  const registry = await Registry.assemble(defaults);
  const commands: Operation[] = [];
  let requests = 0;
  const bridge: Bridge = {
    async progress() {},
    async perform(id, op): Promise<Receipt> {
      if (op.kind === "list")
        return { id, status: "ok", value: { entries: [] } };
      commands.push(op);
      return { id, status: "denied", value: {}, error: "审批模型拒绝" };
    },
    async request(input) {
      requests++;
      expect(input.instructions).toContain("reviewer: model");
      const spec = input.tools.find((t) => t.name === "run_command");
      expect(spec?.parameters.required).toEqual(["program", "args"]);
      const args = { program: "git", args: ["status"] };
      const proposals = [
        { ...args, scope: "host" },
        { ...args, scope: "host", justification: "  " },
        { ...args, scope: "wildcard" },
        { ...args, scope: "workspace", justification: "forged" },
        { ...args, scope: "host", justification: "需要当前 Git 状态" },
        { ...args, scope: "workspace" },
      ];
      return {
        step: "1",
        text: "",
        calls: proposals.map((p, i) => ({
          id: "op" + i,
          name: "run_command",
          arguments: JSON.stringify(p),
        })),
      };
    },
  };
  const result = await registry.run(
    {
      ...task,
      mode: "code",
      permissions: "review",
      policy: {
        sandbox: "workspace-write",
        approval: "always",
        approver: "model",
      },
    },
    bridge,
    new AbortController().signal,
  );
  expect(result).toContain("审批模型拒绝");
  expect(requests).toBe(1);
  expect(commands).toEqual([
    {
      kind: "command",
      program: "git",
      args: ["status"],
      scope: "host",
      justification: "需要当前 Git 状态",
    },
  ]);
  await registry.dispose();
});
