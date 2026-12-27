import { describe, expect, it } from "vitest";
import { Composer } from "../../cli/src/tui/composer.ts";
import { render, type Frame } from "../../cli/src/tui/frame.ts";
import { Keys, type Key } from "../../cli/src/tui/keys.ts";
import { cells, fit } from "../../cli/src/tui/text.ts";
import { safe } from "../../cli/src/terminal.ts";

describe("Codex terminal composer", () => {
  it("does not submit split paste sequences or pasted control characters", () => {
    const events: Key[] = [];
    const keys = new Keys((k) => events.push(k));
    for (const ch of "\x1b[200~换行\r\nyes\r\x03\x1b[201~\r") keys.write(ch);
    expect(events).toEqual([
      { name: "paste", value: "换行\nyes\n\x03" },
      { name: "enter" },
    ]);
    keys.close();
  });
  it("edits whole graphemes and restores the current draft after browsing history", () => {
    const editor = new Composer();
    editor.set("🌱 e\u0301中文");
    editor.handle({ name: "left" }, 20);
    editor.handle({ name: "left" }, 20);
    editor.handle({ name: "backspace" }, 20);
    expect(editor.submit()).toBe("🌱 中文");
    editor.set("draft");
    editor.handle({ name: "up" }, 20);
    expect(editor.value).toBe("🌱 中文");
    editor.handle({ name: "down" }, 20);
    expect(editor.value).toBe("draft");
    expect(cells("中文🔬e\u0301")).toBe(7);
    expect(fit("中文🔬e\u0301", 6)).toBe("中文…");
  });
  it("inserts an @ path at the cursor without touching adjacent text", () => {
    const editor = new Composer();
    editor.set("读一下 @文档 继续");
    editor.cursor = "读一下 @文".length;
    expect(editor.mention()?.query).toBe("文档");
    editor.acceptMention("src/接口 文档.md");
    expect(editor.value).toBe("读一下 src/接口 文档.md 继续");
    expect(editor.cursor).toBe("读一下 src/接口 文档.md ".length);
    editor.handle({ name: "ctrl-z" }, 80);
    expect(editor.value).toBe("读一下 @文档 继续");
    editor.acceptMention("bad\npath");
    expect(editor.value).toBe("读一下 @文档 继续");
    editor.set("user@domain");
    expect(editor.mention()).toBeUndefined();
    editor.set("use $tes");
    expect(editor.mention()?.prefix).toBe("$");
    editor.acceptMention("$testing");
    expect(editor.submit()).toBe("use $testing ");
  });
  it("renders a bounded screen without terminal escapes from chat content", () => {
    for (const [columns, rows] of [
      [32, 8],
      [45, 13],
      [70, 15],
      [120, 40],
    ] as const) {
      const composer = new Composer();
      composer.set("手动输入\n中文⛄".repeat(30));
      const frame: Frame = {
        columns,
        rows,
        title: "CordiAct",
        directory: "/工作区",
        policy: "只读",
        composer,
        model: "example",
        color: true,
        expanded: false,
        offset: 0,
        status: "思考中",
        info: "",
        hint: "",
        footer: "Enter 发送",
        feed: [
          {
            kind: "assistant",
            text: "你好\x1b]52;c;fake\x07\x1b[2J\n```rs\nfn main() {}\n```",
          },
        ],
      };
      const view = render(frame);
      expect(view.output).toHaveLength(rows);
      expect(view.output.every((s) => cells(safe(s)) < columns)).toBe(true);
      expect(view.output.join("")).not.toMatch(/\x1b\]|\x1b\[2J/);
      expect(view.y).toBeLessThan(rows);
      expect(view.x).toBeLessThan(columns);
    }
  });
});
