// Adapted from OpenAI Codex rust-v0.180.0 tui/src/app/transcript_export.rs,
// chatwidget/copy_picker.rs and clipboard_copy.rs (Apache-2.0).
import { homedir } from "node:os";
import { resolve } from "node:path";
import {
  timeline,
  proposalParts,
  textOf,
  record,
  type Agent,
  type SavedTurn,
  type InputItem,
  type Item,
  type Dict,
} from "@cordiact/agent";
import { safe, line } from "./sanitize.ts";
import type { Terminal } from "./terminal.ts";

type UI = Pick<Terminal, "ask" | "notice">;
type Section = "User" | "Assistant" | "Plan" | "Reasoning" | "Activity";
type Cell = { heading: Section; text: string };
const requestBegin = "## My request for Codex:";

function request(item: InputItem) {
  const raw = textOf(item);
  const at = raw.lastIndexOf(requestBegin);
  const value = at < 0 ? raw : raw.slice(at + requestBegin.length).trim();
  const images = (item.content ?? [])
    .filter((c) => c.type === "input_image")
    .map((_, i) => "[Image #" + (i + 1) + "]")
    .filter((label) => !value.includes(label));
  return [value, images.join("\n")].filter(Boolean).join("\n\n");
}

function tool(item: Item) {
  switch (item.type) {
    case "command_execution":
      return ["$ " + String(item.command), item.aggregated_output]
        .filter(Boolean)
        .join("\n");
    case "file_change":
      if (Array.isArray(item.changes))
        return [
          "file changes: " +
            String(item.status) +
            " · " +
            item.changes.length +
            " changes",
          ...item.changes
            .filter(record)
            .map((c) => String(c.kind) + ": " + String(c.path)),
        ].join("\n");
      break;
    case "mcp_tool_call":
      return "mcp tool: " + item.server + "/" + item.tool + " · " + item.status;
    case "collab_tool_call":
      return "agent: " + item.tool + " · " + item.status;
    case "web_search":
      return "search: " + item.query;
    case "todo_list":
      if (Array.isArray(item.items))
        return item.items
          .filter(record)
          .map((t) => (t.completed ? "[x] " : "[ ] ") + t.text)
          .join("\n");
  }
  return "";
}

function* visible(turns: SavedTurn[]): Generator<Cell> {
  for (const turn of turns) {
    for (const { activity, message } of timeline(turn)) {
      if (activity) {
        if (activity.type === "reasoning")
          yield { heading: "Reasoning", text: String(activity.text).trim() };
        else yield { heading: "Activity", text: tool(activity) };
      } else if (message?.role === "user") {
        yield { heading: "User", text: request(message) };
      } else if (message?.role === "assistant") {
        const value = textOf(message);
        if (!turn.planMode) yield { heading: "Assistant", text: value };
        else {
          const { plan, visible: body } = proposalParts(value);
          if (body.trim()) yield { heading: "Assistant", text: body };
          if (plan) yield { heading: "Plan", text: plan };
        }
      }
    }
  }
}
export function markdown(turns: SavedTurn[]) {
  const sections = ["# Codex conversation\n"];
  for (const { heading, text } of visible(turns)) {
    const value = safe(text.replace(/\r\n?/g, "\n")).replace(/\n$/, "");
    if (!value) continue;
    const body = heading === "Activity" ? value.replace(/^/gm, "    ") : value;
    sections.push("## " + heading + "\n\n" + body + "\n");
  }
  if (sections.length === 1) throw Error("当前没有可导出的会话内容");
  return sections.join("\n");
}

export function copyTargets(text: string) {
  const out = [{ label: "完整答复", text }];
  const lines = text.split("\n");
  for (let i = 0; i < lines.length; i++) {
    const row = lines[i]!;
    const open = /^ {0,3}(`{3,}|~{3,})\s*(\S*)/.exec(row);
    if (open) {
      const fence = open[1]!;
      const stop = new RegExp(
        "^ {0,3}" + fence[0] + "{" + fence.length + ",}\\s*$",
      );
      const start = i + 1;
      while (++i < lines.length && !stop.test(lines[i]!)) {}
      const code = lines.slice(start, i).join("\n");
      if (code.trim())
        out.push({ label: open[2] ? open[2] + " 代码" : "代码块", text: code });
    } else if (/^ {0,3}>/.test(row)) {
      const start = i;
      while (i + 1 < lines.length && /^ {0,3}>/.test(lines[i + 1]!)) i++;
      const quote = lines
        .slice(start, i + 1)
        .map((t) => t.replace(/^ {0,3}> ?/, ""))
        .join("\n");
      if (quote.trim()) out.push({ label: "引用", text: quote });
    }
  }
  return out;
}
export function clipboardFrame(
  value: string,
  mode: "direct" | "tmux" | "screen",
) {
  if (!value.trim()) throw Error("没有可复制的内容");
  if (Buffer.byteLength(value) > 100000)
    throw Error("内容超过终端剪贴板上限，请使用 /export 文件名");
  const osc = "\x1b]52;c;" + Buffer.from(value).toString("base64") + "\x07";
  if (mode === "tmux")
    return "\x1bPtmux;" + osc.replaceAll("\x1b", "\x1b\x1b") + "\x1b\\";
  if (mode === "screen")
    return osc
      .match(/.{1,252}/g)!
      .map((chunk) => "\x1bP" + chunk + "\x1b\\")
      .join("");
  return osc;
}

export function copy(ui: UI, value: string) {
  if (!process.stderr.isTTY) throw Error("需要交互终端才能复制");
  process.stderr.write(
    clipboardFrame(
      value,
      process.env.TMUX ? "tmux" : process.env.STY ? "screen" : "direct",
    ),
  );
  ui.notice("已发送剪贴板请求，请粘贴确认。终端不支持时可用 /export 文件名");
}

export async function copySelection(ui: UI, agent: Agent, signal: AbortSignal) {
  const cells = [...visible(await agent.state.history.turns())];
  const last = cells.findLast(
    (c) => (c.heading === "Assistant" || c.heading === "Plan") && c.text.trim(),
  );
  if (!last) throw Error("没有可复制的答复");
  const targets = copyTargets(last.text);
  const labels = targets.map(
    ({ label, text }, index) =>
      label + " · " + (index + 1) + "  " + line(text).slice(0, 72),
  );
  const choice = await ui.ask("选择要复制的内容", labels, signal);
  const chosen = choice && targets[labels.indexOf(choice)];
  if (chosen && !signal.aborted) copy(ui, chosen.text);
}

export async function exportTranscript(
  ui: UI,
  agent: Agent,
  path: string,
  signal: AbortSignal,
) {
  const { history, settings, system } = agent.state;
  const body = markdown(await history.turns());
  if (!path) {
    const choice = await ui.ask(
      "导出会话为 Markdown",
      ["复制到剪贴板", "保存到文件"],
      signal,
    );
    if (!choice || signal.aborted) return;
    if (choice === "复制到剪贴板") return copy(ui, body);
    if (choice !== "保存到文件") return;
    path = (await ui.ask("输入导出文件路径", [], signal))?.trim() ?? "";
    if (!path) return;
  }
  if (
    /[\u0000-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]/.test(path) ||
    path.endsWith("/")
  )
    throw Error("无效的导出文件路径");
  const target = path.startsWith("~/")
    ? resolve(homedir(), path.slice(2))
    : resolve(settings.root, path);
  if (Buffer.byteLength(JSON.stringify(body)) > 64 * 1024 * 1024)
    throw Error("会话过大，无法导出");
  signal.throwIfAborted();
  type Saved = { path: string; conflict?: Dict };
  const saved = await system.call<Saved>("files/export", {
    path: target,
    markdown: body,
  });
  if (saved.conflict) {
    const decision = await ui.ask(
      "文件已存在\n" + safe(saved.path) + "\n输入 yes 确认替换，直接回车取消",
      [],
      signal,
    );
    if (decision !== "yes" || signal.aborted) return ui.notice("已保留原文件");
    await system.call("files/export", {
      path: saved.path,
      markdown: body,
      replace: saved.conflict,
    });
  }
  ui.notice("已保存会话到 " + safe(saved.path));
}
