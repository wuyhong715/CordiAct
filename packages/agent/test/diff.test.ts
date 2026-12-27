import { expect, it, vi } from "vitest";
import { TurnDiff, type Edit } from "../src/loop/diff.ts";
import { DiffPager } from "../../cli/src/tui/diff-pager.ts";
import type { Requests } from "../src/system.ts";
import { cells } from "../../cli/src/tui/text.ts";

const signal = new AbortController().signal;
const edit = (
  path: string,
  before: string | null,
  after: string | null,
  target: string | null = null,
): Edit => ({
  path: "/work/" + path,
  kind: before === null ? "add" : after === null ? "delete" : "update",
  target: target ? "/work/" + target : null,
  before,
  after,
  overwritten: null,
});
const call = () =>
  vi.fn(async (method: string, p: { old: string; new: string }) => {
    if (method !== "text/diff") throw Error("unexpected call");
    return "-" + p.old + "+" + p.new;
  });

it("aggregates net changes in display order and clears stale information", async () => {
  const render = call();
  const diff = new TurnDiff("/work", { call: render } as unknown as Requests);
  await diff.track([edit("b", null, "one")], [], signal);
  const combined = await diff.track([edit("a", "first", "second")], [], signal);
  expect(combined).toMatch(/^diff --git a\/a b\/a/);
  expect(render).toHaveBeenCalledTimes(2);
  expect(await diff.track([], [], signal)).toBeUndefined();
  expect(
    await diff.track(
      [edit("b", "one", null), edit("a", "second", "first")],
      [],
      signal,
    ),
  ).toBe("");
  expect(diff.latest).toBe("");
  await diff.track([edit("b", null, "two")], [], signal);
  expect(await diff.track(null, [], signal)).toBe("");
  expect(
    await diff.track([edit("b", "two", "three")], [], signal),
  ).toBeUndefined();
  expect(diff.latest).toBe("");
});
it("folds rename chains but retains overwritten targets as distinct changes", async () => {
  const diff = new TurnDiff("/work", { call: call() } as unknown as Requests);
  await diff.track(
    [edit("a", "one", "two", "b"), edit("b", "two", "three", "c")],
    [],
    signal,
  );
  expect(diff.latest).toContain("diff --git a/a b/c");
  expect(diff.latest).not.toContain("b/b");
  await diff.track(
    [{ ...edit("c", "three", "four", "d"), overwritten: "old" }],
    [],
    signal,
  );
  expect(diff.latest).toContain("diff --git a/a b/a");
  expect(diff.latest).toContain("diff --git a/d b/d");
  expect(diff.latest).toContain("-old+four");
});
it("keeps a resized diff in bounds and never runs control text from a file", () => {
  const pager = new DiffPager(
    "diff --git a/a b/a\n@@ -1 +1 @@\n-old\n+\x1b[31m有变化\x1b[0m\n" +
      "1234567890\n".repeat(64) +
      "tail",
  );
  expect(pager.render(35, 10, false).output.join("\n")).not.toContain("\x1b");
  pager.handle({ name: "end" });
  for (const rows of [8, 5, 19]) {
    const view = pager.render(24, rows, false);
    expect(view.output).toHaveLength(rows);
    expect(view.output.at(-2)).toBe("tail");
    expect(view.output.every((row) => cells(row) < 24)).toBe(true);
  }
  expect(pager.handle({ name: "paste", value: "q" })).toBe(false);
  expect(pager.handle({ name: "escape" })).toBe(true);
});
