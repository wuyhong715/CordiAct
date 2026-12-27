// Cases adapted from Codex rust-v0.180.0 tui/src/app/recap_tests.rs.
import { describe, expect, it } from "vitest";
import type { SavedTurn } from "../src/loop/history.ts";
import { parseRecap, recapPrompt } from "../src/loop/recap.ts";
import type { InputItem } from "../src/types.ts";

const msg = (role: string, value: string): InputItem => ({
  role,
  type: "message",
  content: [
    { type: role === "assistant" ? "output_text" : "input_text", text: value },
  ],
});
const row = (...messages: InputItem[]): SavedTurn => ({ id: "turn", messages });
const user = (s: string) => msg("user", s);
const assistant = (s: string) => msg("assistant", s);
const data = (turns: SavedTurn[]) =>
  recapPrompt(turns)?.split("\nConversation:\n")[1];

describe("recap transcript", () => {
  it("skips activity, media, plans, empty messages and orphaned answers", () => {
    expect(data([row(assistant("orphan"), user(" "))])).toBeUndefined();
    const turn = row(
      assistant("older"),
      user(" Fix it "),
      user("except A"),
      {
        type: "message",
        role: "user",
        content: [{ type: "input_image", image_url: "secret" }],
      },
      {
        type: "reasoning",
        summary: [{ type: "summary_text", text: "reasoning text" }],
      },
      { type: "function_call_output", output: "secret" },
      msg("developer", "private"),
      assistant("fixed"),
      assistant("tests passed"),
      assistant("<proposed_plan>\nprivate plan\n</proposed_plan>"),
    );
    turn.planMode = true;
    turn.activities = [
      {
        at: 1,
        item: {
          type: "command_execution",
          id: "1",
          aggregated_output: "secret",
        },
      },
    ];
    expect(data([turn])).toBe(
      "User: Fix it\n\nexcept A\n\nAssistant: fixed\n\ntests passed",
    );
  });
  it("keeps eight completed exchanges and a newer pending correction", () => {
    const turns = Array.from({ length: 10 }, (_, i) =>
      row(user("r" + i), assistant("a" + i)),
    );
    turns.push(row(user("wait")));
    expect(data(turns)).toBe(
      Array.from(
        { length: 8 },
        (_, i) => "User: r" + (i + 2) + "\n\nAssistant: a" + (i + 2),
      ).join("\n\n") + "\n\nPending user request: wait",
    );
  });
  it("shares the UTF-8 budget without losing the latest answer or request", () => {
    const huge = "进展🦀".repeat(15000);
    const text = recapPrompt([
      row(user("earlier"), assistant("earlier")),
      row(user("保留问题"), assistant("head" + huge + "tail")),
      row(user("first" + huge + "last")),
    ])!;
    expect(text).toContain("[Earlier exchanges omitted]");
    expect(text).not.toContain("User: earlier");
    expect(text).toContain("User: 保留问题");
    expect(text).toContain("Assistant: head");
    expect(text).toContain("tail\n\nPending user request: first");
    expect(text).toContain("[... excerpted ...]");
    expect(text).toMatch(/last$/);
    expect(text).not.toContain("\ufffd");
    expect(Buffer.byteLength(text)).toBeLessThanOrEqual(32768);
    expect(Buffer.byteLength(text)).toBeGreaterThan(32750);
  });
  it("uses scalar limits and requires the entire schema", () => {
    const summary = "🦀".repeat(700);
    const next = "待".repeat(200);
    expect(parseRecap(JSON.stringify({ summary, next_action: next }))).toEqual({
      summary,
      next,
    });
    expect(parseRecap('{"summary":" ok ","next_action":" "}')).toEqual({
      summary: "ok",
      next: null,
    });
    for (const bad of [
      { summary: "ok" },
      { summary, next_action: next + "x" },
      { summary: summary + "x", next_action: null },
      { summary: " ", next_action: null },
      { summary: "ok", next_action: null, extra: "field" },
      { summary: 5, next_action: null },
    ])
      expect(parseRecap(JSON.stringify(bad))).toBeUndefined();
    expect(parseRecap("no json")).toBeUndefined();
  });
});
