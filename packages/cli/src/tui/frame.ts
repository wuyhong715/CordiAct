// OpenAI Codex rust-v0.180.0 tui/src/{history_cell,status_indicator_widget,
// markdown_stream,bottom_pane/footer}, adapted for an ANSI terminal (Apache-2.0).
import { line, safe } from "../terminal.ts";
import { cells, fit, position, wrap } from "./text.ts";
import type { Composer } from "./composer.ts";
export type Tone =
  | "body"
  | "primary"
  | "quiet"
  | "accent"
  | "success"
  | "warn"
  | "error"
  | "select";
export interface Row {
  text: string;
  tone?: Tone;
}
export type Block = {
  kind: "user" | "assistant" | "tool" | "notice" | "error" | "plan" | "detail";
  text: string;
  detail?: string;
  tone?: Tone;
  cache?: { key: string; rows: Row[] };
};
export interface Picker {
  source?: "mention";
  loading?: boolean;
  title: string;
  items: { label: string; hint?: string; value: string }[];
  selected: number;
}
export interface Frame {
  columns: number;
  rows: number;
  color: boolean;
  title: string;
  model: string;
  directory: string;
  policy: string;
  fullAccess?: boolean;
  feed: Block[];
  composer: Composer;
  status: string;
  info: string;
  footer: string;
  hint: string;
  picker?: Picker;
  question?: string;
  expanded: boolean;
  offset: number;
}
const colors: Record<Tone, string> = {
  body: "0",
  primary: "1",
  quiet: "2",
  accent: "1;36",
  success: "32",
  warn: "33",
  error: "31",
  select: "7",
};
const gutter = 4;
export const inputColumns = (cols: number) => Math.max(2, cols - gutter - 3);
export const plain = (text: string, tone: Tone = "body"): Row => ({
  text,
  tone,
});
function both(left: string, right: string, columns: number) {
  const n = cells(right);
  const space = columns - n - cells(left);
  if (space >= 2) return left + " ".repeat(space) + right;
  return n > columns * 0.55
    ? fit(left, columns)
    : fit(left, columns - n - 2) + "  " + right;
}
// Keep the active permissions visible even when the path needs the entire
// second line. Short landscape terminals share the first line with the title.
function withPolicy(label: string, policy: string, columns: number) {
  if (!policy) return fit(label, columns);
  const right = policy + " ";
  const room = columns - cells(right) - 2;
  if (room < 5) return fit("  " + policy, columns);
  return both(fit(label, room), right, columns);
}
function rowsFor(block: Block, max: number, expanded: boolean) {
  const key = max + "-" + expanded;
  if (block.cache?.key === key) return block.cache.rows;
  const rows: Row[] = [];
  const { kind } = block;
  if (kind === "user" || kind === "assistant") rows.push(plain(""));
  if (kind === "detail" && !expanded) return rows;
  const prefix = {
    user: "› ",
    assistant: "• ",
    tool: "↳ ",
    notice: "  ",
    error: "× ",
    plan: "  ",
    detail: "  ",
  }[kind];
  const tone =
    block.tone ??
    (
      {
        user: "accent",
        assistant: "body",
        tool: "quiet",
        notice: "body",
        error: "error",
        plan: "success",
        detail: "quiet",
      } as const
    )[kind];
  const content = safe(block.text).replaceAll("\t", "    ");
  let first = true;
  let code = false;
  for (const raw of content.split("\n")) {
    let text = raw;
    let rowTone: Tone = tone;
    if (kind === "assistant") {
      if (/^\s*```/.test(raw)) {
        code = !code;
        text = code ? "┌─ " + raw.trim().slice(3) : "└─";
        rowTone = "quiet";
      } else if (code) text = "│ " + raw;
      else if (/^#{1,6}\s/.test(raw)) {
        text = raw.replace(/^#+\s+/, "");
        rowTone = "primary";
      }
    }
    for (const part of wrap(text, max - gutter - 1)) {
      rows.push(plain("  " + (first ? prefix : "  ") + part.value, rowTone));
      first = false;
    }
  }
  if (expanded && block.detail) {
    for (const part of wrap(safe(block.detail), max - 6))
      rows.push(plain("    │ " + part.value, "quiet"));
  }
  block.cache = { key, rows };
  return rows;
}
function history(state: Frame, limit: number, max: number): Row[] {
  const lines: Row[] = [];
  if (!state.feed.length) {
    if (limit > 4) lines.push(plain(""), plain("  开始编程对话", "primary"));
    lines.push(plain("  /resume  继续已有会话    /model  切换模型", "quiet"));
    if (limit > 6)
      lines.push(plain("  /plan    先制定计划      /review 审查改动", "quiet"));
    if (limit > 7)
      lines.push(plain("  @        引用文件        $       选择技能", "quiet"));
  } else {
    // Walk backwards so a long transcript does not block each keystroke.
    const groups: Row[][] = [];
    let count = 0;
    for (
      let i = state.feed.length - 1;
      i >= 0 && count < limit + state.offset;
      i--
    ) {
      const group = rowsFor(state.feed[i]!, max, state.expanded);
      groups.push(group);
      count += group.length;
    }
    const all = groups.reverse().flat();
    const bottom = Math.max(
      Math.min(limit, all.length),
      all.length - state.offset,
    );
    lines.push(...all.slice(Math.max(0, bottom - limit), bottom));
  }
  return lines.slice(-limit);
}
export function render(s: Frame) {
  const max = Math.max(4, s.columns - 1);
  const height = Math.max(1, s.rows);
  const tiny = height < 12;
  const wide = max >= 62;
  const title = "  ◆ " + line(s.title);
  const policy = line(s.policy);
  const compact = tiny && !!policy;
  const header = [
    plain(
      compact
        ? withPolicy(title, policy, max)
        : both(title, line(s.model) + " ", max),
      compact && s.fullAccess ? "error" : "primary",
    ),
  ];
  if (!tiny) {
    const path = line(s.directory);
    const leaf = path.slice(path.lastIndexOf("/") + 1);
    const label =
      !wide && leaf && cells(path) + cells(policy) + 5 > max ? leaf : path;
    header.push(
      plain(
        withPolicy("  " + label, policy, max),
        s.fullAccess ? "error" : "quiet",
      ),
    );
  }
  const rule = plain("─".repeat(max), "quiet");
  header.push(rule);
  const cols = inputColumns(s.columns);
  const draft = wrap(s.composer.value, cols, true);
  const cursor = position(s.composer.value, s.composer.cursor, draft);
  const cap = Math.max(1, Math.min(8, Math.floor((height - 4) / 3)));
  const top = Math.max(0, cursor.y - cap + 1);
  const box = draft
    .slice(top, top + cap)
    .map((l, i) => plain((i === 0 ? "  › " : "    ") + l.value));
  if (!s.composer.value) box[0] = plain("  › " + s.hint, "quiet");
  let panel: Row[] = [];
  if (s.picker) {
    const pick = s.picker;
    const limit = Math.max(
      1,
      Math.min(8, height - header.length - box.length - 6),
    );
    const first = Math.max(
      0,
      Math.min(
        pick.selected - Math.floor(limit / 2),
        pick.items.length - limit,
      ),
    );
    panel.push(plain("  " + line(pick.title), "accent"));
    if (!pick.items.length)
      panel.push(
        plain(pick.loading ? "    查找中…" : "    无匹配结果", "quiet"),
      );
    for (const [i, row] of pick.items.slice(first, first + limit).entries()) {
      const focus = first + i === pick.selected;
      const left = (focus ? "  › " : "    ") + line(row.label);
      panel.push(
        plain(
          both(left, line(row.hint ?? "") + "  ", max),
          focus ? "select" : "body",
        ),
      );
    }
  }
  const footer = [plain("  " + line(s.footer), "quiet")];
  const status = plain(
    both("  " + line(s.status), wide ? line(s.info) + " " : "", max),
    s.question ? "warn" : "quiet",
  );
  const tail = [...panel, status, rule, ...box, ...footer];
  if (!tiny) tail.splice(tail.length - 1, 0, rule);
  const space = Math.max(0, height - header.length - tail.length);
  const content = s.question
    ? wrap(safe(s.question).replaceAll("\t", "    "), max - 4).map((p) =>
        plain("  " + p.value, "primary"),
      )
    : history(s, space, max);
  const end =
    content.length - Math.min(s.offset, Math.max(0, content.length - space));
  if (s.question && content.length > space) {
    const range = end - space + 1 + "–" + end + "/" + content.length;
    status.text = both(
      "  " + (max < 45 ? "PgUp/PgDn" : line(s.status)),
      range + " ",
      max,
    );
  }
  const body = s.question
    ? content.slice(Math.max(0, end - space), end)
    : content;
  while (body.length < space) body.push(plain(""));
  const all = [...header, ...body, ...tail].slice(-height);
  const y =
    height - footer.length - (tiny ? 0 : 1) - box.length + cursor.y - top;
  const output = all.map((row) => {
    const value = fit(row.text, max);
    if (!value) return "";
    const style = row.tone ?? "body";
    const code = s.color ? colors[style] : style === "select" ? "7" : "0";
    return code === "0" ? value : "\x1b[" + code + "m" + value + "\x1b[0m";
  });
  return {
    output,
    contentRows: space,
    x: Math.min(s.columns - 1, 4 + cursor.x),
    y: Math.max(0, Math.min(height - 1, y)),
  };
}
