// Shared commands for the remote and embedded 0.180.0 app-server TUI.
import type { Model } from "@codex-v2/Model";
import type { SandboxPolicy } from "@codex-v2/SandboxPolicy";
import type { AskForApproval } from "@codex-v2/AskForApproval";
import type { ApprovalsReviewer } from "@codex-v2/ApprovalsReviewer";
import { assets, record, string, type Dict } from "@cordiact/agent";
import {
  hints,
  line,
  safe,
  type Terminal,
  type SessionView,
} from "./terminal.ts";
import { copy, copyTargets } from "./transcript.ts";
import { slashReview } from "./review.ts";
import type { Client } from "./server/client.ts";

export type Selection =
  | { type: "new"; cwd?: string; title?: string }
  | { type: "overview" }
  | { type: "resume" | "fork"; id?: string; cwd?: string };
export interface Workspace extends SessionView {
  client: Client;
  ui: Terminal;
  signal: AbortSignal;
  select: (selection: Selection) => Promise<void>;
  diff?: string;
  answer?: string;
  sandbox: SandboxPolicy;
  reviewer: ApprovalsReviewer;
  approval: AskForApproval;
}
export function policy(
  sandbox: SandboxPolicy,
  approval: AskForApproval,
  reviewer: ApprovalsReviewer,
) {
  const mode =
    {
      readOnly: "只读",
      workspaceWrite: "工作区写入",
      dangerFullAccess: "完全访问",
      externalSandbox: "外部沙盒",
    }[sandbox.type] ?? "自定义沙盒";
  const auto =
    approval !== "never" &&
    (reviewer === "auto_review" || reviewer === "guardian_subagent");
  return {
    sandbox,
    approval,
    reviewer,
    fullAccess: sandbox.type === "dangerFullAccess",
    policy:
      mode +
      " · " +
      (auto
        ? "独立审核"
        : typeof approval === "string"
          ? approval
          : "分项审批"),
  };
}

export function turnOptions(c: Workspace) {
  return {
    model: c.model,
    effort: c.effort ?? undefined,
    collaborationMode: {
      mode: c.plan ? "plan" : "default",
      settings: {
        model: c.model,
        reasoning_effort: c.effort ?? null,
        developer_instructions: null,
      },
    },
  };
}

type Action = {
  text?: string;
  method?: "review/start" | "thread/compact/start" | "thread/shellCommand";
  params?: Dict;
};
const commands = new Set([
  "/help",
  "/agents",
  "/new",
  "/clear",
  "/resume",
  "/fork",
  "/rename",
  "/archive",
  "/model",
  "/effort",
  "/permissions",
  "/approve",
  "/status",
  "/pwd",
  "/diff",
  "/plan",
  "/default",
  "/init",
  "/compact",
  "/review",
  "/copy",
  "/goal",
  "/ps",
  "/clean",
  "/stop",
  "/skills",
  "/mcp",
  "/plugins",
  "/exit",
  "/quit",
]);
export const workspaceHints = hints.filter(([command]) =>
  commands.has(command!.split(" ")[0]!),
);

async function models(client: Client) {
  const result: Model[] = [];
  let cursor: string | null = null;
  const seen = new Set<string>();
  do {
    const page: { data: Model[]; nextCursor: string | null } =
      await client.call("model/list", { cursor, limit: 100 });
    result.push(...page.data);
    cursor = page.nextCursor;
    if (cursor && seen.has(cursor)) throw Error("repeated model/list cursor");
    if (cursor) seen.add(cursor);
  } while (cursor);
  return result;
}

export async function actions(
  c: Workspace,
  input: string,
): Promise<Action | undefined> {
  const { client, ui, signal, id: threadId } = c;
  if (input.startsWith("!")) {
    const command = input.slice(1).trim();
    if (!command || command !== safe(command))
      throw Error("命令为空或包含控制字符");
    if (
      await ui.approve(
        {
          kind: "command",
          title: "在会话主机上运行",
          detail: line(c.root) + "\n" + command,
          unsandboxed: true,
        },
        signal,
      )
    )
      return { method: "thread/shellCommand", params: { command } };
    return;
  }
  const name = input.trim().split(/\s+/, 1)[0]!;
  const value = input.trim().slice(name.length).trim();
  const edit = (params: Dict) =>
    client.call("thread/settings/update", { threadId, ...params });
  const notice = (s: string) => ui.notice(safe(s));
  switch (name) {
    case "/help":
      notice(workspaceHints.map((row) => row.join("  ")).join("\n"));
      break;
    case "/agents":
      await c.select({ type: "overview" });
      break;
    case "/new":
    case "/clear":
      await c.select({ type: "new", title: value || undefined });
      break;
    case "/resume":
      await c.select({ type: "resume", id: value || undefined });
      break;
    case "/fork":
      await c.select({ type: "fork", id: value || threadId });
      break;
    case "/rename": {
      const title = value || (await ui.ask("输入会话名称", [], signal));
      if (!title) return;
      await client.call("thread/name/set", { threadId, name: title });
      c.title = title;
      break;
    }
    case "/archive":
      await client.call("thread/archive", { threadId });
      await c.select({ type: "new" });
      return;
    case "/pwd":
      notice(c.root);
      break;
    case "/status":
      notice(
        [
          c.title || threadId,
          c.root,
          c.model + " · " + (c.effort ?? "默认"),
          c.policy,
        ]
          .map(line)
          .join("\n"),
      );
      break;
    case "/diff":
      notice(c.diff || "本次连接尚无文件改动");
      break;
    case "/model":
    case "/effort": {
      const list = await models(client);
      if (name === "/model") {
        const model =
          value ||
          (await ui.choose(
            "选择模型",
            list.map((m) => ({
              label: m.displayName,
              hint: m.description,
              value: m.model,
            })),
            signal,
            c.model,
          ));
        if (!model) return;
        const effort = list.find(
          (m) => m.model === model,
        )?.defaultReasoningEffort;
        await edit({ model, effort });
        c.model = model;
        c.effort = effort;
      } else {
        const choices =
          list.find((m) => m.model === c.model)?.supportedReasoningEfforts ??
          [];
        if (!choices.length && !value)
          throw Error("当前模型未提供思考强度选项");
        const effort =
          value ||
          (await ui.choose(
            "选择思考强度",
            choices.map((m) => ({
              label: m.reasoningEffort,
              value: m.reasoningEffort,
              hint: m.description,
            })),
            signal,
            c.effort ?? undefined,
          ));
        if (!effort) return;
        if (
          choices.length &&
          !choices.some((m) => m.reasoningEffort === effort)
        )
          throw Error("不支持的思考强度");
        await edit({ effort });
        c.effort = effort;
      }
      notice(c.model + " · " + (c.effort ?? "默认"));
      break;
    }
    case "/permissions": {
      const next =
        value ||
        (await ui.choose(
          "沙盒权限",
          [
            { label: "只读", value: "read-only" },
            { label: "工作区写入", value: "workspace-write" },
            { label: "完全访问", value: "danger-full-access" },
          ],
          signal,
        ));
      if (!next) return;
      const sandbox: SandboxPolicy | undefined =
        next === "read-only"
          ? { type: "readOnly", networkAccess: false }
          : next === "workspace-write"
            ? {
                type: "workspaceWrite",
                writableRoots: [],
                networkAccess: false,
                excludeTmpdirEnvVar: false,
                excludeSlashTmp: false,
              }
            : next === "danger-full-access"
              ? { type: "dangerFullAccess" }
              : undefined;
      if (!sandbox) throw Error("请选择只读、工作区写入或完全访问");
      if (
        sandbox.type === "dangerFullAccess" &&
        (await ui.ask("将解除沙盒限制，输入 yes 确认", [], signal)) !== "yes"
      )
        return;
      await edit({ sandboxPolicy: sandbox });
      Object.assign(c, policy(sandbox, c.approval, c.reviewer));
      notice(c.policy);
      break;
    }
    case "/approve": {
      const next =
        value ||
        (await ui.choose(
          "审批方式",
          [
            { label: "人工审批", value: "user" },
            { label: "独立模型审核", value: "auto-review" },
            { label: "仅信任已知命令", value: "untrusted" },
            { label: "按请求审批", value: "on-request" },
            { label: "禁止请求额外权限", value: "never" },
          ],
          signal,
        ));
      if (!next) return;
      const reviewer =
        next === "auto-review" || next === "auto_review"
          ? "auto_review"
          : "user";
      const approval =
        next === "never" || next === "untrusted" || next === "on-request"
          ? next
          : ["user", "auto-review", "auto_review"].includes(next)
            ? "on-request"
            : undefined;
      if (!approval) throw Error("不支持的审批方式");
      await edit({ approvalPolicy: approval, approvalsReviewer: reviewer });
      Object.assign(c, policy(c.sandbox, approval, reviewer));
      notice(c.policy);
      break;
    }
    case "/plan":
    case "/default": {
      c.plan = name === "/plan";
      if (value) return { text: value };
      await edit(turnOptions(c));
      break;
    }
    case "/init":
      return { text: assets.prompts.init! };
    case "/compact":
      return { method: "thread/compact/start", params: {} };
    case "/review":
      return {
        method: "review/start",
        params: { target: slashReview(input), delivery: "inline" },
      };
    case "/copy": {
      if (!c.answer) throw Error("没有可复制的答复");
      const targets = copyTargets(c.answer);
      const index = await ui.choose(
        "选择要复制的内容",
        targets.map((r, i) => ({
          label: r.label,
          value: String(i),
          hint: line(r.text).slice(0, 72),
        })),
        signal,
      );
      if (index != null) copy(ui, targets[Number(index)]!.text);
      break;
    }
    case "/goal": {
      const method = !value ? "get" : value === "clear" ? "clear" : "set";
      const result = await client.call("thread/goal/" + method, {
        threadId,
        ...(method === "set"
          ? {
              origin: "user",
              ...(value === "pause" || value === "resume"
                ? { status: value === "pause" ? "paused" : "active" }
                : { objective: value }),
            }
          : {}),
      });
      notice(
        record(result.goal)
          ? line(result.goal.objective) + " · " + line(result.goal.status)
          : method === "clear"
            ? "目标已清除"
            : "尚未设置目标",
      );
      break;
    }
    case "/ps":
    case "/stop":
    case "/clean": {
      const op =
        name === "/ps"
          ? "list"
          : name === "/clean" || !value
            ? "clean"
            : "terminate";
      const rows = await client.call("thread/backgroundTerminals/" + op, {
        threadId,
        processId: value || undefined,
      });
      if (op === "list") {
        const data = Array.isArray(rows.data) ? rows.data : [];
        notice(
          data
            .map((r) => line(r.processId) + "  " + line(r.command))
            .join("\n") || "没有后台终端",
        );
      } else
        notice(
          op === "clean"
            ? "已清理后台终端"
            : rows.terminated
              ? "终端已停止"
              : "没有该终端",
        );
      break;
    }
    case "/skills":
    case "/mcp":
    case "/plugins": {
      const method =
        name === "/skills"
          ? "skills/list"
          : name === "/mcp"
            ? "mcpServerStatus/list"
            : "plugin/list";
      const result = await client.call(method, { cwds: [c.root] });
      const data = result.data ?? result.marketplaces;
      const rows = Array.isArray(data)
        ? data.flatMap((d) => d.skills ?? d.plugins ?? d)
        : [];
      notice(
        rows
          .filter(record)
          .map(
            (r) =>
              line(string(r.name ?? r.id ?? "")) +
              (r.description ? "  " + line(r.description) : ""),
          )
          .join("\n") || "没有可用条目",
      );
      break;
    }
    default:
      throw Error("未知会话命令 " + line(name) + "，输入 /help 查看可用命令");
  }
  if (!["/new", "/clear", "/resume", "/fork", "/agents"].includes(name))
    ui.remoteHeader(c);
}
