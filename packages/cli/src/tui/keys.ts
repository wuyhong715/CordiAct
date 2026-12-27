// OpenAI Codex rust-v0.180.0 tui/src/{keymap,bottom_pane/paste_burst}.rs
// (Apache-2.0), adapted to Node's raw terminal stream.
export type Key = { name: string; value?: string };
const special: Record<string, string> = {
  "\r": "enter",
  "\n": "newline",
  "\t": "tab",
  "\x7f": "backspace",
  "\b": "backspace",
  "\x1b\r": "newline",
  "\x1b\n": "newline",
  "\x1b\x7f": "delete-word",
  "\x1bb": "word-left",
  "\x1bf": "word-right",
  "\x1bd": "delete-next-word",
  "\x1b[A": "up",
  "\x1b[B": "down",
  "\x1b[C": "right",
  "\x1b[D": "left",
  "\x1bOA": "up",
  "\x1bOB": "down",
  "\x1bOC": "right",
  "\x1bOD": "left",
  "\x1b[H": "home",
  "\x1b[F": "end",
  "\x1bOH": "home",
  "\x1bOF": "end",
  "\x1b[1~": "home",
  "\x1b[4~": "end",
  "\x1b[3~": "delete",
  "\x1b[5~": "page-up",
  "\x1b[6~": "page-down",
  "\x1b[Z": "backtab",
  "\x1b[1;5D": "word-left",
  "\x1b[1;5C": "word-right",
  "\x1b[1;3D": "word-left",
  "\x1b[1;3C": "word-right",
  "\x1b[13;2u": "newline",
  "\x1b[27;2;13~": "newline",
  "\x1b[13;5u": "newline",
};
const startPaste = "\x1b[200~";
const endPaste = "\x1b[201~";
const maxPaste = 512 * 1024;

export class Keys {
  #pending = "";
  #paste?: string;
  #timer?: NodeJS.Timeout;
  readonly #emit: (key: Key) => void;
  constructor(emit: (key: Key) => void) {
    this.#emit = emit;
  }
  close() {
    clearTimeout(this.#timer);
    this.#pending = "";
    this.#paste = undefined;
  }
  write(chunk: string) {
    clearTimeout(this.#timer);
    this.#pending += chunk;
    while (this.#pending) {
      const s = this.#pending;
      if (this.#paste !== undefined) {
        const end = s.indexOf(endPaste);
        if (end === -1) {
          // A terminator may straddle reads. Don't dispatch any part of a
          // bracketed paste as a keystroke, even after an overflow.
          const keep = Math.min(s.length, endPaste.length - 1);
          if (this.#paste.length <= maxPaste)
            this.#paste += s.slice(0, s.length - keep);
          this.#pending = s.slice(s.length - keep);
          return;
        }
        const value = this.#paste + s.slice(0, end);
        this.#paste = undefined;
        this.#pending = s.slice(end + endPaste.length);
        this.#emit(
          value.length > maxPaste
            ? { name: "overflow" }
            : { name: "paste", value: value.replace(/\r\n?/g, "\n") },
        );
        continue;
      }
      if (s.startsWith(startPaste)) {
        this.#pending = s.slice(startPaste.length);
        this.#paste = "";
        continue;
      }
      let token = s[0]!;
      if (token === "\x1b") {
        if (s[1] === "\x1b") {
          this.#pending = s.slice(1);
          this.#emit({ name: "escape" });
          continue;
        }
        const csi = s.startsWith("\x1b[") || s.startsWith("\x1bO");
        const sequence = csi
          ? s.match(/^\x1b(?:\[[0-?]*[ -/]*[@-~]|O[A-Z])/)?.[0]
          : s.length >= 2
            ? s.slice(0, 2)
            : undefined;
        if (!sequence) {
          if (s.length > 64) {
            this.#pending = "";
            return;
          }
          this.#timer = setTimeout(() => {
            const esc = this.#pending === "\x1b";
            this.#pending = "";
            if (esc) this.#emit({ name: "escape" });
          }, 45);
          return;
        }
        token = sequence;
      } else if (!/[\x00-\x1f\x7f]/.test(token)) {
        const value = s.match(/^[^\x00-\x1f\x7f]+/)![0];
        this.#pending = s.slice(value.length);
        this.#emit({ name: "text", value });
        continue;
      }
      this.#pending = s.slice(token.length);
      const code = token.charCodeAt(0);
      const ctrl =
        code >= 1 && code <= 26
          ? "ctrl-" + String.fromCharCode(96 + code)
          : undefined;
      const name = special[token] ?? ctrl;
      if (name) this.#emit({ name });
    }
  }
}
