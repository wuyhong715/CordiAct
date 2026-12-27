// OpenAI Codex rust-v0.180.0 tui/src/bottom_pane/{textarea,chat_composer,
// chat_composer_history}.rs, adapted to the Node event loop (Apache-2.0).
import { split, width, wrap, position } from "./text.ts";
import type { Key } from "./keys.ts";
import { safe } from "../terminal.ts";

export class Composer {
  value = "";
  cursor = 0;
  history: string[] = [];
  #kill = "";
  #at = -1;
  #before = "";
  #column?: number;
  #undo: { value: string; cursor: number }[] = [];
  #snapshot() {
    this.#undo.push({ value: this.value, cursor: this.cursor });
    if (this.#undo.length > 60) this.#undo.shift();
    this.#at = -1;
  }
  #replace(from: number, to: number, value: string) {
    if (from === to && !value) return;
    if (this.value.length + value.length - (to - from) > 512 * 1024) return;
    this.#snapshot();
    this.value = this.value.slice(0, from) + value + this.value.slice(to);
    this.cursor = from + value.length;
  }
  mention() {
    const left = this.value.slice(0, this.cursor);
    const match = left.match(/(?:^|\s)([@$])([^\s@$]*)$/u);
    if (!match || (match[1] === "@" && !match[2])) return;
    const start = this.cursor - match[2]!.length - 1;
    const tail = this.value.slice(this.cursor).match(/^[^\s@$]*/u)![0];
    const query = match[2]! + tail;
    if (query.length > 256 || (match[1] === "$" && !/^[\w.-]*$/.test(query)))
      return;
    return { prefix: match[1]!, query, start, end: this.cursor + tail.length };
  }
  acceptMention(replacement: string) {
    const token = this.mention();
    if (
      !token ||
      safe(replacement) !== replacement ||
      /[\r\n\t]/.test(replacement)
    )
      return;
    const space = this.value[token.end] === " ";
    this.#replace(token.start, token.end + (space ? 1 : 0), replacement + " ");
  }
  set(value: string) {
    this.value = safe(value).replaceAll("\t", "    ");
    this.cursor = this.value.length;
    this.#at = -1;
    this.#column = undefined;
    this.#undo = [];
  }
  submit(remember = true) {
    const value = this.value;
    if (remember && value.trim())
      this.history = [value, ...this.history.filter((v) => v !== value)].slice(
        0,
        100,
      );
    this.set("");
    return value;
  }
  #vertical(step: number, columns: number) {
    const lines = wrap(this.value, columns, true);
    const { x, y } = position(this.value, this.cursor, lines);
    const line = lines[y + step];
    if (!line) {
      const at = this.#at - step;
      if (at >= this.history.length || at < -1) return;
      if (this.#at === -1) this.#before = this.value;
      this.set(at < 0 ? this.#before : this.history[at]!);
      this.#at = at;
      return;
    }
    this.#column ??= x;
    this.cursor = line.start;
    let col = 0;
    for (const g of split(line.value)) {
      col += width(g.segment);
      if (col > this.#column) break;
      this.cursor += g.segment.length;
    }
    if (this.cursor === lines[y + step + 1]?.start)
      this.cursor = this.#previous();
  }
  #previous() {
    return split(this.value).containing(this.cursor - 1)?.index ?? 0;
  }
  #next() {
    const g = split(this.value).containing(this.cursor);
    return g ? g.index + g.segment.length : this.value.length;
  }
  #left() {
    return this.value.slice(0, this.cursor).replace(/\S+\s*$|\s+$/u, "").length;
  }
  #right() {
    return (
      this.value.length -
      this.value.slice(this.cursor).replace(/^\s*\S+|^\s+/u, "").length
    );
  }
  handle(key: Key, columns: number) {
    const { name, value } = key;
    if (name !== "up" && name !== "down") this.#column = undefined;
    const start = () => this.value.slice(0, this.cursor).lastIndexOf("\n") + 1;
    const end = () => {
      const pos = this.value.indexOf("\n", this.cursor);
      return pos < 0 ? this.value.length : pos;
    };
    const cut = (a: number, b: number) => {
      this.#kill = this.value.slice(a, b);
      this.#replace(a, b, "");
    };
    switch (name) {
      case "text":
      case "paste":
        this.#replace(
          this.cursor,
          this.cursor,
          safe(value ?? "").replaceAll("\t", "    "),
        );
        break;
      case "newline":
        this.#replace(this.cursor, this.cursor, "\n");
        break;
      case "left":
      case "ctrl-b":
        this.cursor = this.#previous();
        break;
      case "right":
      case "ctrl-f":
        this.cursor = this.#next();
        break;
      case "home":
      case "ctrl-a":
        this.cursor = start();
        break;
      case "end":
      case "ctrl-e":
        this.cursor = end();
        break;
      case "word-left":
        this.cursor = this.#left();
        break;
      case "word-right":
        this.cursor = this.#right();
        break;
      case "up":
      case "ctrl-p":
        this.#vertical(-1, columns);
        break;
      case "down":
      case "ctrl-n":
        this.#vertical(1, columns);
        break;
      case "backspace":
        this.#replace(this.#previous(), this.cursor, "");
        break;
      case "delete":
      case "ctrl-d":
        this.#replace(this.cursor, this.#next(), "");
        break;
      case "ctrl-u":
        cut(start(), this.cursor);
        break;
      case "ctrl-k":
        cut(this.cursor, Math.max(end(), this.#next()));
        break;
      case "ctrl-w":
      case "delete-word":
        cut(this.#left(), this.cursor);
        break;
      case "delete-next-word":
        cut(this.cursor, this.#right());
        break;
      case "ctrl-y":
        this.#replace(this.cursor, this.cursor, this.#kill);
        break;
      case "ctrl-z": {
        const prev = this.#undo.pop();
        if (prev) {
          this.cursor = prev.cursor;
          this.value = prev.value;
        }
        break;
      }
      default:
        return false;
    }
    return true;
  }
}
