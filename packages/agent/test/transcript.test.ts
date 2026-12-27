import { readFileSync } from "node:fs";
import { expect, it } from "vitest";
import {
  clipboardFrame,
  copyTargets,
  markdown,
} from "../../cli/src/transcript.ts";
import { activity } from "../src/loop/activities.ts";
import { replay } from "../../cli/src/server/protocol.ts";
import type { InputItem, SavedTurn } from "../src/index.ts";

const user = (value: string, image = false): InputItem => ({
  type: "message",
  role: "user",
  content: [
    { type: "input_text", text: value },
    ...(image
      ? [{ type: "input_image" as const, image_url: "do-not-export-image" }]
      : []),
  ],
});
const answer = (value: string): InputItem => ({
  type: "message",
  role: "assistant",
  content: [{ type: "output_text", text: value }],
});

it("matches the pinned Codex Markdown transcript snapshot", () => {
  const snapshot = readFileSync(
    new URL(
      "../../../.upstream/codex-rs/tui/src/app/snapshots/codex_tui__app__transcript_export__tests__markdown_transcript.snap",
      import.meta.url,
    ),
    "utf8",
  );
  const turns: SavedTurn[] = [
    {
      id: "a",
      messages: [
        user(
          "IDE context\n## My request for Codex:\nExplain \x1b[31m**the change**\x1b[0m",
        ),
        answer("```rust\nlet answer = 42;\n```"),
      ],
    },
    {
      id: "b",
      planMode: true,
      messages: [answer("<proposed_plan>\ncompleted plan\n</proposed_plan>")],
      activities: [
        {
          at: 1,
          item: { type: "command_execution", id: "cmd", command: "cargo test" },
        },
      ],
    },
    {
      id: "c",
      messages: [user("", true), user("[Image #1] describe this", true)],
    },
  ];
  expect(markdown(turns)).toBe(
    snapshot.slice(snapshot.indexOf("# Codex conversation")),
  );
});

it("uses the same public activity and summary to resume in an editor", () => {
  const command = activity(
    {
      id: "local",
      type: "command_execution",
      command: "printf ok",
      exit_code: 0,
      aggregated_output: "ok",
      status: "completed",
      private: "hidden",
    },
    "call-1",
    { processId: "12", cwd: "/tmp" },
  );
  const turn: SavedTurn = {
    id: "t",
    messages: [user("hello"), answer("done")],
    activities: [
      {
        at: 1,
        item: {
          type: "reasoning",
          id: "reason",
          summary: ["A", "B"],
          text: "A\nB",
        },
      },
      { at: 1, item: command! },
    ],
  };
  const { items } = replay(turn);
  expect(items.map((i) => i.type)).toEqual([
    "userMessage",
    "reasoning",
    "commandExecution",
    "agentMessage",
  ]);
  expect(items[1]).toMatchObject({ summary: ["A", "B"], content: [] });
  expect(items[2]).toMatchObject({
    id: "call-1",
    cwd: "/tmp",
    processId: "12",
    aggregatedOutput: "ok",
  });
  expect(markdown([turn])).toContain(
    "## Reasoning\n\nA\nB\n\n## Activity\n\n    $ printf ok\n    ok\n\n## Assistant",
  );
  expect(command).not.toHaveProperty("private");
  expect(markdown([turn])).not.toContain("hidden");
  expect(() => markdown([])).toThrow();
});

it("keeps complete content when choosing a fenced code block or quote", () => {
  const message =
    "hi\n````ts\nlet x = 1;\n```\n````\n> first\n> second\n~~~rust\nfn main() {}\n~~~";
  expect(copyTargets(message).map((item) => item.text)).toEqual([
    message,
    "let x = 1;\n```",
    "first\nsecond",
    "fn main() {}",
  ]);
});
it("writes bounded OSC 52 frames without interpolating source control bytes", () => {
  const value = "编程\x1b]0;x\x07";
  const osc = "\x1b]52;c;" + Buffer.from(value).toString("base64") + "\x07";
  expect(clipboardFrame(value, "direct")).toBe(osc);
  expect(clipboardFrame(value, "tmux")).toBe("\x1bPtmux;\x1b" + osc + "\x1b\\");
  expect(clipboardFrame(value, "screen")).toBe("\x1bP" + osc + "\x1b\\");
  expect(() => clipboardFrame("测".repeat(33334), "direct")).toThrow();
});
