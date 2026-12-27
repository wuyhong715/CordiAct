// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/tui/src/app/
// sidebar_document/diff.rs and pager.rs (Apache-2.0).
import { safe } from "../terminal.ts";
import { fit, split, width } from "./text.ts";
import type { Key } from "./keys.ts";

function clipped(value: string, offset: number, limit: number) {
  if (!offset) return fit(value, limit);
  let pos = 0;
  for (const { segment, index } of split(value)) {
    if (pos >= offset) return fit("‹" + value.slice(index), limit);
    pos += width(segment);
  }
  return "";
}

export class DiffPager {
  readonly #lines: string[];
  readonly #files: number[] = [];
  #top = 0;
  #offset = 0;
  #height = 1;
  #widest = 0;
  #plus = 0;
  #minus = 0;
  constructor(value: string) {
    this.#lines = safe(value).replaceAll("\t", "    ").split("\n");
    let hunk = false;
    this.#lines.forEach((line, i) => {
      this.#widest = Math.max(this.#widest, line.length * 2);
      if (line.startsWith("diff --git ")) {
        this.#files.push(i);
        hunk = false;
      } else if (line.startsWith("@@")) hunk = true;
      else if (hunk && line.startsWith("+")) this.#plus++;
      else if (hunk && line.startsWith("-")) this.#minus++;
    });
  }
  handle(key: Key) {
    const command = key.name === "text" ? key.value : key.name;
    switch (command) {
      case "q":
      case "escape":
      case "ctrl-c":
      case "ctrl-d":
      case "enter":
        return true;
      case "up":
      case "k":
        this.#top--;
        break;
      case "down":
      case "j":
        this.#top++;
        break;
      case "left":
        this.#offset = Math.max(0, this.#offset - 12);
        break;
      case "right":
        this.#offset = Math.min(this.#widest, this.#offset + 12);
        break;
      case "page-up":
        this.#top -= this.#height;
        break;
      case "page-down":
      case " ":
        this.#top += this.#height;
        break;
      case "home":
      case "g":
        this.#top = this.#offset = 0;
        break;
      case "end":
      case "G":
        this.#top = this.#lines.length;
        break;
      case "n":
        this.#top = this.#files.find((i) => i > this.#top) ?? this.#top;
        this.#offset = 0;
        break;
      case "p":
        this.#top = this.#files.findLast((i) => i < this.#top) ?? 0;
        this.#offset = 0;
        break;
    }
    this.#clamp();
    return false;
  }
  #clamp() {
    this.#top = Math.max(
      0,
      Math.min(this.#top, this.#lines.length - this.#height),
    );
  }
  render(columns: number, rows: number, color: boolean) {
    const max = Math.max(1, columns - 1);
    const paint = (value: string, code: string) =>
      color && value && code ? `\x1b[${code}m${value}\x1b[0m` : value;
    if (this.#top > 0 && this.#top + this.#height >= this.#lines.length)
      this.#top = this.#lines.length;
    this.#height = Math.max(1, rows - 2);
    this.#clamp();
    const output = [
      paint(
        fit(
          `  工作区差异    +${this.#plus}  −${this.#minus}     ${this.#top + 1} / ${this.#lines.length}`,
          max,
        ),
        "1",
      ),
    ];
    for (let i = 0; i < this.#height; i++) {
      const line = this.#lines[i + this.#top] ?? "";
      const tone =
        line.startsWith("diff --git ") ||
        line === "已暂存" ||
        line === "未暂存与未跟踪"
          ? "1;36"
          : line.startsWith("@@")
            ? "36"
            : line.startsWith("+")
              ? "32"
              : line.startsWith("-")
                ? "31"
                : line.startsWith("index ")
                  ? "2"
                  : "";
      output.push(paint(clipped(line, this.#offset, max), tone));
    }
    output.push(
      paint(
        fit(
          "  Esc 返回   ↑↓ 滚动   ←→ 横移   PgUp/PgDn 翻页   n/p 切换文件",
          max,
        ),
        "2",
      ),
    );
    return { output: output.slice(0, rows), x: 0, y: Math.max(0, rows - 1) };
  }
}
