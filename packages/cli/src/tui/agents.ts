// Adapted from OpenAI Codex rust-v0.180.0 tui/src/app/{agent_picker,
// agents_overview_details,agent_status_feed}.rs (Apache-2.0).
import type { Agent } from "@cordiact/agent";
import { line, safe } from "../sanitize.ts";
import type { Key } from "./keys.ts";
import { fit, wrap } from "./text.ts";

type Member = Agent["state"]["group"]["members"][number];
const names = {
  pending_init: "等待中",
  running: "运行中",
  interrupted: "已中断",
  completed: "已完成",
  errored: "出错",
  shutdown: "已关闭",
};
function title(m: Member) {
  return line(m.path) + "  ·  " + line(m.nickname) + "  ·  " + names[m.status];
}
function detail(m: Member) {
  const { model, agentVersion } = m.state.options;
  return [
    title(m),
    line(model) +
      "  ·  " +
      agentVersion +
      "  ·  " +
      (agentVersion === "v2" ? "由父代理调度" : "可直接跟进"),
    "",
    "任务",
    safe(m.task),
    "",
    m.status === "running" ? "当前进度" : "结果",
    safe(m.message ?? (m.progress || names[m.status])),
  ].join("\n");
}
export function agentListing(agent: Agent, includeRoot: boolean) {
  const rows = agent.state.group.members.map(detail);
  if (!rows.length) rows.push("当前会话没有子代理");
  if (includeRoot)
    rows.unshift(
      "主对话  " + agent.id + "  ·  " + line(agent.state.options.model),
    );
  return rows.join("\n\n");
}
export class AgentPane {
  readonly #agent: Agent;
  readonly #root: boolean;
  #index = 0;
  #follow?: Member;
  takeFollowUp() {
    const member = this.#follow;
    this.#follow = undefined;
    return member;
  }
  #canFollow(member?: Member) {
    return (
      member &&
      member.status !== "shutdown" &&
      !member.run &&
      member.state.options.agentVersion === "v1"
    );
  }
  #offset = 0;
  #height = 1;
  #max = 0;
  #cached?: { source: string; columns: number; lines: string[] };
  constructor(agent: Agent, root: boolean) {
    this.#agent = agent;
    this.#root = root;
  }
  handle(key: Key) {
    const action = key.name === "text" ? key.value : key.name;
    const members = this.#agent.state.group.members;
    switch (action) {
      case "f": {
        const selected = members[this.#index];
        if (!this.#canFollow(selected)) return false;
        this.#follow = selected;
        return true;
      }
      case "escape":
      case "q":
      case "ctrl-c":
      case "ctrl-d":
      case "enter":
        return true;
      case "tab":
      case "down":
      case "j":
      case "backtab":
      case "up":
      case "k": {
        if (!members.length) break;
        const step = ["up", "backtab", "k"].includes(action) ? -1 : 1;
        this.#index = (this.#index + members.length + step) % members.length;
        this.#offset = 0;
        break;
      }
      case "page-down":
      case " ":
        this.#offset += this.#height;
        break;
      case "page-up":
        this.#offset -= this.#height;
        break;
      case "home":
      case "g":
        this.#offset = 0;
        break;
      case "end":
      case "G":
        this.#offset = this.#max;
        break;
    }
    this.#offset = Math.min(this.#max, Math.max(0, this.#offset));
    return false;
  }
  render(columns: number, rows: number, color: boolean) {
    const members = this.#agent.state.group.members;
    const selected = members[this.#index];
    const width = Math.max(1, columns - 1);
    const paint = (value: string, code: string) => {
      const text = fit(value, width);
      return color && text ? `\x1b[${code}m${text}\x1b[0m` : text;
    };
    const active = members.filter((m) => m.run).length;
    const output = [
      paint(
        "  " +
          (this.#root ? "代理概览" : "子代理") +
          "    " +
          members.length +
          " 个任务  ·  " +
          active +
          " 运行中",
        "1",
      ),
    ];
    if (this.#root && rows > 9)
      output.push(
        paint(
          "  主对话  " +
            line(this.#agent.state.options.model) +
            "  ·  " +
            this.#agent.id,
          "2",
        ),
      );
    const count = Math.min(
      members.length,
      Math.max(1, Math.min(6, Math.floor((rows - 4) / 3))),
    );
    const start = Math.max(
      0,
      Math.min(members.length - count, this.#index - Math.floor(count / 2)),
    );
    for (const member of members.slice(start, start + count)) {
      const mark = member === selected;
      output.push(
        paint((mark ? "  › " : "    ") + title(member), mark ? "1;36" : "2"),
      );
    }
    if (rows > 5)
      output.push(paint("  " + "─".repeat(Math.max(0, width - 4)), "2"));
    const source = selected ? detail(selected) : "当前会话没有子代理";
    if (this.#cached?.source !== source || this.#cached.columns !== columns)
      this.#cached = {
        source,
        columns,
        lines: wrap(source, Math.max(2, width - 4)).map((row) => row.value),
      };
    const lines = this.#cached.lines;
    this.#height = Math.max(1, rows - output.length - 1);
    this.#max = Math.max(0, lines.length - this.#height);
    this.#offset = Math.min(this.#offset, this.#max);
    for (let i = 0; i < this.#height; i++) {
      const value = lines[this.#offset + i] ?? "";
      output.push(
        paint(
          "  " + value,
          ["任务", "结果", "当前进度"].includes(value) ? "1" : "",
        ),
      );
    }
    output.push(
      paint(
        "  ↑↓ 切换代理    " +
          (this.#canFollow(selected) ? "f 跟进    " : "") +
          "PgUp/PgDn 翻页    Esc 返回",
        "2",
      ),
    );
    return { output: output.slice(0, rows), x: 0, y: Math.max(0, rows - 1) };
  }
}
