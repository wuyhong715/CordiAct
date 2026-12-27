// TypeScript port of OpenAI Codex rust-v0.180.0
// tui/src/app/agents_overview_{view,grouping,selection}.rs (Apache-2.0).
import type { Thread } from "@codex-v2/Thread";
import type { ThreadReadState } from "@codex-v2/ThreadReadState";
import { line } from "../sanitize.ts";
import type { Key } from "./keys.ts";
import { cells, fit, wrap } from "./text.ts";

export type Task = { thread: Thread; read?: ThreadReadState | null };
export type OverviewAction =
  | { type: "new" }
  | { type: "open" | "archive" | "read" | "unread"; task: Task };
export const taskName = ({ thread: t }: Task) =>
  line(t.name || t.preview || t.id);
const states = ["全部", "等待输入", "运行中", "就绪", "非活跃"] as const;
function bucket({ thread: t, read }: Task) {
  if (t.status.type === "active") return t.status.activeFlags.length ? 1 : 2;
  return t.status.type === "systemError" || read?.firstUnread
    ? 1
    : t.status.type === "idle"
      ? 3
      : 4;
}
export const statusName = (task: Task) => {
  const { status } = task.thread;
  if (status.type === "systemError") return "出错";
  if (
    status.type === "active" &&
    status.activeFlags.includes("waitingOnApproval")
  )
    return "等待审批";
  if (status.type !== "active" && task.read?.firstUnread) return "未读";
  return states[bucket(task)];
};
function directory(task: Task) {
  return line(task.thread.cwd) || "/";
}
function padding(text: string, width: number) {
  const clipped = fit(text, width);
  return clipped + " ".repeat(Math.max(0, width - cells(clipped)));
}

export class Overview {
  #group = 0;
  #filter = 0;
  #index = 0;
  #height = 1;
  #help = false;
  #search = false;
  #text = "";
  #tasks: Task[] = [];
  action?: OverviewAction;
  error = "";
  constructor(tasks: Task[], current?: string) {
    this.#tasks = tasks;
    this.#index = Math.max(
      0,
      this.#visible().findIndex((t) => t.thread.id === current),
    );
  }
  update(tasks: Task[]) {
    const id = this.#visible()[this.#index]?.thread.id;
    this.#tasks = tasks;
    const next = this.#visible().findIndex((t) => t.thread.id === id);
    if (next >= 0) this.#index = next;
    this.error = "";
  }
  #key(t: Task) {
    if (this.#group === 2) return "";
    if (this.#group === 0)
      return t.thread.projectId || t.thread.gitInfo?.originUrl || directory(t);
    return directory(t);
  }
  #visible() {
    const groups = new Map<string, Task[]>();
    for (const t of this.#tasks) {
      if (this.#filter && bucket(t) !== this.#filter) continue;
      if (
        this.#text &&
        !(taskName(t) + " " + directory(t) + " " + t.thread.id)
          .toLowerCase()
          .includes(this.#text.toLowerCase())
      )
        continue;
      const key = this.#key(t);
      if (!groups.has(key)) groups.set(key, []);
      groups.get(key)!.push(t);
    }
    const rows = Array.from(groups.values()).flat();
    this.#index = Math.min(this.#index, Math.max(0, rows.length - 1));
    return rows;
  }
  handle(key: Key) {
    const name = key.name === "text" ? key.value : key.name;
    if (this.#search) {
      if (name === "escape" || name === "ctrl-c") {
        this.#text = "";
        this.#search = false;
      } else if (name === "enter") this.#search = false;
      else if (name === "backspace")
        this.#text = Array.from(this.#text).slice(0, -1).join("");
      else if ((key.name === "text" || key.name === "paste") && key.value)
        this.#text = (this.#text + line(key.value)).slice(0, 256);
      this.#index = 0;
      return false;
    }
    if (this.#help) {
      this.#help = false;
      return false;
    }
    const rows = this.#visible();
    const selected = rows[this.#index];
    switch (name) {
      case "ctrl-c":
      case "ctrl-d":
      case "q":
        return true;
      case "escape":
        if (!this.#text) return true;
        this.#text = "";
        this.#index = 0;
        break;
      case "/":
        this.#search = true;
        break;
      case "?":
        this.#help = true;
        break;
      case "ctrl-g":
        this.#group = (this.#group + 1) % 3;
        this.#index = 0;
        break;
      case "tab":
      case "backtab":
        this.#filter =
          (this.#filter + (name === "tab" ? 1 : states.length - 1)) %
          states.length;
        this.#index = 0;
        break;
      case "up":
      case "k":
        this.#index--;
        break;
      case "down":
      case "j":
        this.#index++;
        break;
      case "page-up":
        this.#index -= this.#height;
        break;
      case "page-down":
        this.#index += this.#height;
        break;
      case "home":
        this.#index = 0;
        break;
      case "end":
        this.#index = rows.length - 1;
        break;
      case "n":
        this.action = { type: "new" };
        return true;
      case "m":
      case "a":
      case "enter":
        if (selected) {
          this.action = {
            type:
              name === "enter"
                ? "open"
                : name === "a"
                  ? "archive"
                  : selected.read?.firstUnread
                    ? "read"
                    : "unread",
            task: selected,
          };
          return true;
        }
    }
    this.#index = Math.max(0, Math.min(rows.length - 1, this.#index));
    return false;
  }
  render(columns: number, rows: number, color: boolean) {
    const width = Math.max(1, columns - 1);
    const paint = (s: string, code = "") =>
      color && code ? "\x1b[" + code + "m" + s + "\x1b[0m" : s;
    const out: string[] = [];
    const add = (s: string, code = "") => out.push(paint(fit(s, width), code));
    const data = this.#visible();
    const selected = data[this.#index];
    const counts = states.map(
      (name, i) =>
        (this.#filter === i ? "› " : "") +
        name +
        " " +
        (i
          ? this.#tasks.filter((t) => bucket(t) === i).length
          : this.#tasks.length),
    );
    add(
      "  代理指挥中心    分组 · " +
        ["项目", "目录", "关闭"][this.#group] +
        "   Ctrl+G",
      "1;36",
    );
    add("  " + counts.join("   "), "1");
    add("  " + "─".repeat(Math.max(0, width - 4)), "2");
    const dual = width >= 78;
    const left = dual ? Math.floor(width * 0.52) : width;
    const right = width - left - 3;
    const body = Math.max(1, rows - out.length - 2);
    this.#height = Math.max(1, Math.floor(body / 2));
    const labels: { text: string; code?: string }[] = [];
    const totals = new Map<string, number>();
    for (const t of data)
      totals.set(this.#key(t), (totals.get(this.#key(t)) ?? 0) + 1);
    let group: string | undefined;
    let focus = 0;
    for (const t of data) {
      const key = this.#key(t);
      if (key && group !== key) {
        group = key;
        labels.push({
          text: "  " + directory(t) + "  " + totals.get(key),
          code: "2",
        });
      }
      const active = t === selected;
      if (active) focus = labels.length;
      labels.push({
        text:
          (active ? "  › " : "    ") +
          (bucket(t) <= 2 ? "● " : "○ ") +
          taskName(t),
        code: active ? "1;36" : "",
      });
      labels.push({
        text: "      " + statusName(t),
        code: bucket(t) === 1 ? "33" : "2",
      });
    }
    if (!data.length)
      labels.push({
        text: this.#text ? "  找不到匹配的会话" : "  暂无任务，按 n 新建",
      });
    const start = Math.max(
      0,
      Math.min(labels.length - body, focus - Math.floor(body / 2)),
    );
    const t = selected?.thread;
    const details =
      t && selected
        ? [
            taskName(selected),
            statusName(selected),
            "",
            "模型  " + line(t.model ?? "默认"),
            "思考  " + line(t.reasoningEffort ?? "默认"),
            "",
            "项目",
            directory(selected),
            "",
            line(t.preview),
            "",
            line(t.id),
          ]
        : [];
    const info = dual
      ? details.flatMap((s) => wrap(s, Math.max(2, right)).map((r) => r.value))
      : [];
    const help = [
      "↑↓ 选择任务    Enter 打开    n 新建",
      "Tab / Shift+Tab 切换任务状态",
      "Ctrl+G 按项目或目录分组",
      "/ 搜索    m 标记已读或未读",
      "a 归档    Esc 返回",
    ];
    for (let i = 0; i < body; i++) {
      if (this.#help) {
        add("  " + (help[i] ?? ""));
        continue;
      }
      const row = labels[start + i];
      const label = paint(padding(row?.text ?? "", left), row?.code);
      out.push(
        label + (dual ? paint(" │ ", "2") + fit(info[i] ?? "", right) : ""),
      );
    }
    add(
      this.error
        ? "  " + line(this.error)
        : this.#text || this.#search
          ? "  搜索  " + line(this.#text) + (this.#search ? "▏" : "")
          : "",
      this.error ? "31" : "36",
    );
    add(
      "  ? 帮助   Esc 返回   ↑↓ 选择   Enter 打开   n 新建   / 搜索   Tab 筛选",
      "2",
    );
    return { output: out.slice(0, rows), x: 0, y: Math.max(0, rows - 1) };
  }
}
