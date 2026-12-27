import { describe, expect, it } from "vitest";
import type { Thread } from "@codex-v2/Thread";
import { Overview, type Task } from "../../cli/src/tui/overview.ts";
import { cells } from "../../cli/src/tui/text.ts";
function task(name: string, status: Thread["status"] = { type: "idle" }): Task {
  return {
    thread: {
      id: name,
      name,
      cwd: "/some/path",
      status,
      model: "local",
      preview: "ready",
    } as Thread,
  };
}
const rows = [
  task("工程 🌿"),
  task("Review", { type: "active", activeFlags: ["waitingOnApproval"] }),
  task("Working", { type: "active", activeFlags: [] }),
];
describe("Codex agents overview", () => {
  it("filters approvals and keeps focus by thread across refreshes", () => {
    const panel = new Overview(rows);
    panel.handle({ name: "tab" });
    panel.update(rows.toReversed());
    const text = panel.render(108, 24, false).output.join("\n");
    expect(text).toContain("等待审批");
    expect(text).not.toContain("工程");
    expect(panel.handle({ name: "enter" })).toBe(true);
    expect(panel.action).toMatchObject({ type: "open", task: rows[1] });
  });
  it("does not dispatch commands from pasted text or render terminal escapes", () => {
    const panel = new Overview([task("\x1b[32m不可信内容\x1b[0m")]);
    expect(panel.handle({ name: "paste", value: "anq" })).toBe(false);
    expect(panel.action).toBeUndefined();
    for (const width of [16, 38, 78, 100]) {
      const frame = panel.render(width, 14, false);
      expect(frame.output.length).toBe(14);
      expect(frame.output.every((s) => cells(s) < width)).toBe(true);
      expect(frame.output.join("\n")).not.toContain("\x1b");
    }
  });
  it("supports new sessions from an empty overview and live search", () => {
    const panel = new Overview([]);
    panel.handle({ name: "text", value: "n" });
    expect(panel.action).toEqual({ type: "new" });
    const filled = new Overview(rows);
    for (const value of "/工程") filled.handle({ name: "text", value });
    expect(filled.handle({ name: "enter" })).toBe(false);
    expect(filled.handle({ name: "enter" })).toBe(true);
    expect(filled.action).toMatchObject({ type: "open", task: rows[0] });
  });
});
