// Width-aware wrapping for the TypeScript port of Codex tui/src/wrapping.rs.
const graphemes = new Intl.Segmenter(undefined, { granularity: "grapheme" });
export function split(value: string) {
  return graphemes.segment(value);
}
export function width(g: string) {
  const n = g.codePointAt(0) ?? 0;
  if (n < 32 || /^[\p{Mark}\p{Cf}]+$/u.test(g)) return 0;
  if (n < 127 && g.length === 1) return 1;
  return (n >= 0x1100 &&
    (n <= 0x115f ||
      n === 0x2329 ||
      n === 0x232a ||
      (n >= 0x2e80 && n <= 0xa4cf && n !== 0x303f) ||
      (n >= 0xac00 && n <= 0xd7a3) ||
      (n >= 0xf900 && n <= 0xfaff) ||
      (n >= 0xfe10 && n <= 0xfe19) ||
      (n >= 0xfe30 && n <= 0xfe6f) ||
      (n >= 0xff01 && n <= 0xff60) ||
      (n >= 0xffe0 && n <= 0xffe6) ||
      (n >= 0x20000 && n <= 0x3fffd))) ||
    /\p{Emoji_Presentation}|\ufe0f/u.test(g)
    ? 2
    : 1;
}
export function cells(value: string) {
  let n = 0;
  for (const g of split(value)) n += width(g.segment);
  return n;
}
export function fit(value: string, limit: number, tail = "…") {
  if (limit <= 0) return "";
  let count = 0,
    last = 0;
  for (const g of split(value)) {
    count += width(g.segment);
    if (count > limit) return value.slice(0, last) + tail;
    if (count <= limit - (tail ? 1 : 0)) last = g.index + g.segment.length;
  }
  return value;
}
export interface Line {
  start: number;
  value: string;
  width: number;
}
export function wrap(value: string, columns: number, editing = false) {
  const rows: Line[] = [];
  columns = Math.max(2, columns);
  let current: Line = { start: 0, value: "", width: 0 };
  for (const { segment, index } of split(value)) {
    const n = segment === "\t" ? 4 - (current.width % 4) : width(segment);
    if (segment === "\n" || current.width + n > columns) {
      rows.push(current);
      current = {
        start: index + (segment === "\n" ? 1 : 0),
        value: "",
        width: 0,
      };
      if (segment === "\n") continue;
    }
    current.value += segment === "\t" ? " ".repeat(n) : segment;
    current.width += n;
  }
  rows.push(current);
  if (editing && current.width >= columns)
    rows.push({ start: value.length, value: "", width: 0 });
  return rows;
}
export function position(value: string, cursor: number, rows: Line[]) {
  const y = Math.max(
    0,
    rows.findLastIndex((row) => row.start <= cursor),
  );
  const x = cells(value.slice(rows[y]!.start, cursor));
  return { x, y };
}
