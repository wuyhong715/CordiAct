// Adapted from OpenAI Codex rust-v0.180.0 tui/src/app_server_session.rs.
// Only the interactive client can answer requests for the selected thread.
import {
  object,
  record,
  string,
  describePermissions,
  parsePermissions,
  type McpInput,
  type Dict,
} from "@cordiact/agent";
import type { ThreadItem } from "@codex-v2/ThreadItem";
import { safe, line, type Terminal } from "./terminal.ts";

function profile(value: unknown, cwd: string) {
  const raw = object(value);
  if (Object.keys(raw).some((k) => k !== "fileSystem" && k !== "network"))
    throw Error("不支持的权限请求");
  return parsePermissions(
    { network: raw.network, file_system: raw.fileSystem },
    cwd,
  );
}

export class Prompts {
  thread?: string;
  #changes = new Map<string, string>();
  constructor(readonly terminal: Terminal) {}
  track(method: string, p: Dict) {
    if (p.threadId !== this.thread || !record(p.item)) return;
    const item = p.item as ThreadItem;
    if (item.type !== "fileChange") return;
    if (method === "item/completed") this.#changes.delete(item.id);
    if (method === "item/started")
      this.#changes.set(
        item.id,
        item.changes.map((c) => line(c.path) + "\n" + safe(c.diff)).join("\n"),
      );
  }
  async request(method: string, p: Dict, signal: AbortSignal): Promise<Dict> {
    signal.throwIfAborted();
    if (!this.thread || this.thread !== p.threadId)
      throw Error("request belongs to another thread");
    const ui = this.terminal;
    switch (method) {
      case "item/commandExecution/requestApproval":
      case "item/fileChange/requestApproval": {
        const file = method === "item/fileChange/requestApproval";
        if (
          Array.isArray(p.availableDecisions) &&
          !p.availableDecisions.includes("accept")
        )
          return { decision: "decline" };
        const cwd = string(p.cwd ?? "");
        const extra = p.additionalPermissions
          ? describePermissions(profile(p.additionalPermissions, cwd))
          : "";
        const detail = [
          file ? this.#changes.get(string(p.itemId)) : p.command,
          cwd && "目录  " + line(cwd),
          p.grantRoot && "写入  " + line(p.grantRoot),
          p.networkApprovalContext &&
            "网络访问  " + JSON.stringify(p.networkApprovalContext),
          extra,
        ]
          .filter(Boolean)
          .join("\n");
        if (!detail && !p.reason) return { decision: "decline" };
        const ok = await ui.approve(
          {
            kind: file ? "patch" : "command",
            title: file ? "远端文件修改" : "远端命令",
            detail,
            explanation: p.reason ? line(p.reason) : undefined,
            unsandboxed: !file || !!p.grantRoot,
          },
          signal,
        );
        return { decision: ok ? "accept" : "decline" };
      }
      case "item/permissions/requestApproval": {
        const cwd = string(p.cwd);
        const permissions = profile(p.permissions, cwd);
        const result = await ui.permissions(
          {
            callId: string(p.itemId),
            cwd,
            permissions,
            reason: p.reason ? line(p.reason) : undefined,
          },
          signal,
        );
        if (!result) return { permissions: {}, scope: "turn" };
        const { file_system, network } = result.permissions;
        return {
          permissions: { network, fileSystem: file_system },
          scope: result.scope,
        };
      }
      case "item/tool/requestUserInput": {
        if (!Array.isArray(p.questions)) throw Error("invalid questions");
        const answers: Dict = Object.create(null);
        for (const q of p.questions) {
          const r = object(q);
          if (r.isSecret) throw Error("不在远程会话中收集密码");
          const choices = Array.isArray(r.options)
            ? r.options.map((v) => object(v))
            : [];
          const labels = choices.map((v) => line(string(v.label)));
          const answer = await ui.ask(
            [
              line(r.header ?? ""),
              safe(string(r.question)),
              ...choices
                .filter((o) => o.description)
                .map((o) => line(o.label) + "  ·  " + line(o.description)),
            ]
              .filter(Boolean)
              .join("\n"),
            labels,
            signal,
          );
          if (
            !answer ||
            (!r.isOther && labels.length && !labels.includes(answer))
          )
            return { answers: {} };
          answers[string(r.id)] = { answers: [answer] };
        }
        return { answers };
      }
      case "mcpServer/elicitation/request": {
        if (p.mode !== "url" && p.mode !== "form")
          return { action: "decline", content: null, _meta: null };
        const result = await ui.elicit(p as McpInput, signal);
        return {
          action: result?.action ?? "cancel",
          content: result?.content ?? null,
          _meta: null,
        };
      }
      default:
        throw Error("unsupported interactive request " + line(method));
    }
  }
}
