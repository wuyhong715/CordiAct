import { mkdtemp, mkdir, writeFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, it, expect } from "vitest";
import { normalize, receipt } from "../src/loop/history.ts";
import { instructions, projectPath } from "../src/loop/context.ts";
import { Lane } from "../src/tools/router.ts";
import { truncate } from "../src/tools/shell.ts";
import { assets, modelInfo } from "../src/assets.ts";
import type { InputItem, Settings } from "../src/types.ts";
import { defaults } from "../src/index.ts";
import { parse } from "../../cli/src/args.ts";
import { safe } from "../../cli/src/terminal.ts";

const call = (id: string): InputItem => ({
  type: "function_call",
  name: "exec_command",
  call_id: id,
  arguments: "{}",
});
describe("Codex response history", () => {
  it("repairs an unfinished pair without replaying the call", () => {
    const pair = normalize([call("a"), { type: "message", role: "user" }]);
    expect(pair.map((i) => i.type)).toEqual([
      "function_call",
      "function_call_output",
      "message",
    ]);
    expect(pair[1]?.call_id).toBe("a");
    expect(normalize(pair)).toEqual(pair);
  });
  it("drops unmatched, duplicate and mismatched results", () => {
    const out = receipt("function_call", "a", "text");
    const list = normalize([
      receipt("function_call", "missing", "x"),
      call("a"),
      call("a"),
      receipt("custom_tool_call", "a", "bad"),
      out,
      out,
    ]);
    expect(list).toEqual([call("a"), out]);
  });
  it("retains independent calls in original order", () => {
    const list = [
      call("a"),
      call("b"),
      receipt("function_call", "b", "two"),
      receipt("function_call", "a", "one"),
    ];
    expect(normalize(list)).toEqual(list);
  });
});
describe("tool scheduling", () => {
  it("allows parallel reads but respects both sides of a write barrier", async () => {
    const order: string[] = [];
    const lane = new Lane();
    const held = Promise.withResolvers<void>();
    const readers = [
      lane.schedule(true, async () => {
        order.push("a");
        await held.promise;
        order.push("b");
      }),
      lane.schedule(true, async () => {
        order.push("c");
      }),
    ];
    const writer = lane.schedule(false, async () => {
      order.push("write");
    });
    const tail = lane.schedule(true, async () => {
      order.push("after");
    });
    await Promise.resolve();
    expect(order).toEqual(["a", "c"]);
    held.resolve();
    await Promise.all([...readers, writer, tail]);
    expect(order).toEqual(["a", "c", "b", "write", "after"]);
  });
  it("releases the lane after a failure", async () => {
    const lane = new Lane();
    await expect(
      lane.schedule(false, async () => {
        throw Error("failure");
      }),
    ).rejects.toThrow();
    expect(await lane.schedule(false, async () => 3)).toBe(3);
  });
  it("keeps both ends of lengthy tool output", () => {
    const value = truncate("HEAD" + "a".repeat(5000) + "TAIL", 100);
    expect(value).toMatch(/^HEAD.*\n.*truncated.*\n.*TAIL$/);
  });
});
describe("release source and user controls", () => {
  it("distinguishes direct and code-mode models", () => {
    expect(assets.codex).toBe("0.181.0-alpha.32");
    expect(modelInfo("gpt-6.3-astra").tool_mode).toBe("code_mode_only");
    expect(modelInfo("gpt-5.5").tool_mode).toBeNull();
    expect(modelInfo("third-party").slug).toBe("third-party");
  });
  it("creates a disposable plugin graph", async () => {
    const plugins = defaults();
    expect(plugins.ids()).toContain("codex-loop");
    expect(typeof plugins.get("loop")).toBe("function");
    expect(() => plugins.tools("codex-loop", () => [])).toThrow("duplicate");
    await expect(plugins.load("./from-repo.ts")).rejects.toThrow("absolute");
    await plugins.close();
  });
  it("limits project instructions to the nearest repository", async () => {
    const base = await mkdtemp(join(tmpdir(), "ca-test-"));
    try {
      await mkdir(join(base, "home"));
      await mkdir(join(base, "repo", ".git"), { recursive: true });
      const sub = join(base, "repo", "src");
      await mkdir(sub);
      await writeFile(join(base, "AGENTS.md"), "outside");
      await writeFile(join(base, "repo", "AGENTS.md"), "inside");
      await writeFile(join(sub, "HINT.md"), "fallback");
      const dirs = await projectPath(sub);
      expect(dirs).toEqual([join(base, "repo"), sub]);
      const doc = await instructions(
        {
          home: join(base, "home"),
          root: sub,
          project_doc_fallback_filenames: ["HINT.md", "../AGENTS.md"],
        } as Settings,
        dirs,
      );
      expect(doc).not.toContain("outside");
      expect(doc).toContain("inside");
      expect(doc).toContain("fallback");
    } finally {
      await rm(base, { recursive: true });
    }
  });
  it("parses explicit command permissions and rejects contradictory settings", () => {
    const result = parse([
      "-C",
      ".",
      "exec",
      "resume",
      "--last",
      "--json",
      "-s",
      "workspace-write",
      "go",
    ]);
    expect(result.resume).toEqual({ id: "last", fork: false });
    expect(result.init.sandbox).toBe("workspace-write");
    expect(result.interactive).toBe(false);
    expect(() =>
      parse(["--dangerously-bypass-approvals-and-sandbox", "-s", "read-only"]),
    ).toThrow();
  });
  it("sanitizes model and tool terminal escapes", () => {
    expect(safe("a\x1b[32mb\x1b[0m\u202ec")).toBe("abc");
    expect(safe("\x1b]52;c;YWJj\x07")).not.toContain("\x1b");
  });
});
