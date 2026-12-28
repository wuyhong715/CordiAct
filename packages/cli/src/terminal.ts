// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/tui/src/{app,slash_command}.rs
// and exec/src/event_processor_with_jsonl_output.rs (Apache-2.0).
import { createInterface } from "node:readline/promises";
import { line, safe } from "./sanitize.ts";
import { exportTranscript, copySelection } from "./transcript.ts";
import { relative, resolve as resolvePath } from "node:path";
import {
  type Access,
  type PermissionChange,
  type Agent,
  type ApprovalRequest,
  type PermissionRequest,
  type ReviewEvent,
  type Settings,
  describePermissions,
  type Interaction,
  type ThreadEvent,
  type Item,
  aborted,
  assets,
  background,
  clean,
  modelInfo,
  catalogModels,
  listSessions,
  errorText,
} from "@cordiact/agent";
import type { Args } from "./args.ts";
import { agentListing } from "./tui/agents.ts";
import {
  taskName,
  statusName,
  type Task,
  type OverviewAction,
} from "./tui/overview.ts";
import { terminalInput } from "./elicitation.ts";
import type { McpInput } from "@cordiact/agent";
import { gitDiff } from "./git-diff.ts";
import { usageLines } from "./usage.ts";

export { line, safe } from "./sanitize.ts";
const slash = [
  "/help",
  "/cd",
  "/worktree",
  "/pwd",
  "/init",
  "/agents",
  "/subagents",
  "/copy",
  "/export",
  "/ps",
  "/stop",
  "/clean",
  "/new",
  "/clear",
  "/rollout",
  "/side",
  "/btw",
  "/back",
  "/model",
  "/status",
  "/resume",
  "/fork",
  "/compact",
  "/recap",
  "/review",
  "/diff",
  "/skills",
  "/plugins",
  "/mcp",
  "/trust",
  "/goal",
  "/plan",
  "/default",
  "/permissions",
  "/approve",
  "/exit",
  "/quit",
];
export const hints = [
  ["/help", "查看命令与快捷键"],
  ["/effort [等级]", "查看或切换思考强度"],
  ["/memories", "查看当前目录的记忆设置"],
  ["/pwd", "查看当前工作目录"],
  ["/worktree", "在新工作树继续或新建对话，管理已有工作树"],
  ["/cd [目录]", "切换工作目录，已保存的对话将在目标目录分叉"],
  ["/usage", "查看本次会话用量"],
  ["/model [名称]", "查看或切换模型"],
  ["/status", "会话、模型、权限与额度"],
  ["/permissions [档案]", "查看或切换沙盒权限"],
  ["/approve [方式]", "人工审批、独立模型审核或审批策略"],
  ["/review [要求]", "审查当前改动，也可用 --base 或 --commit"],
  ["/diff", "查看 Git 差异"],
  ["/copy", "复制最近答复或其中的代码、引用"],
  ["/export [文件]", "导出完整会话为 Markdown"],
  ["/agents", "查看主对话和当前代理任务"],
  ["/subagents", "查看子代理的进度与结果"],
  ["/init", "生成项目指引 AGENTS.md"],
  ["/ps", "查看当前会话的后台终端"],
  ["/stop", "停止当前会话的后台终端（也可用 /clean）"],
  ["/compact", "压缩会话上下文"],
  ["/recap", "让模型回顾近期进展，不改变对话上下文"],
  ["/new [名称]", "开始新对话"],
  ["/clear [名称]", "清屏并开始新对话，保留已保存的记录"],
  ["/rollout", "查看当前会话的日志路径"],
  ["/side [问题]", "从当前上下文开启临时旁聊"],
  ["/btw [问题]", "临时旁聊，等同 /side"],
  ["/back", "结束旁聊并返回主会话"],
  ["/rename 名称", "为当前会话命名"],
  ["/archive", "归档当前会话并开启新会话"],
  ["/resume [ID]", "列出或恢复会话"],
  ["/fork", "从当前会话分支"],
  ["/skills", "查看技能"],
  ["/plan [问题]", "进入规划模式，可在对话中回答问题"],
  ["/default", "回到默认模式"],
  ["/goal [目标]", "查看或设置目标，可用 pause、resume、clear"],
  ["/mcp", "查看 MCP 服务"],
  ["/trust", "管理当前目录的指令和技能信任"],
  ["/plugins", "已加载的插件"],
  ["/exit", "退出"],
];
function describeAccess(c: Access) {
  return [
    c.permissions?.active?.id ?? c.sandbox,
    "审批  " + c.approval + " · " + (c.reviewer ?? "user"),
    "网络  " + (c.permissions?.network_access ? "允许" : "受限"),
    ...(c.sandbox === "danger-full-access"
      ? ["完全访问 · 命令将脱离沙盒，可读写整个系统"]
      : (c.permissions?.writable_roots ?? []).map((p) => "可写  " + line(p))),
  ];
}

export function sideCommand(input: string) {
  return /^\/(?:side|btw)(?:\s+([\s\S]*))?$/.exec(input.trim());
}

export type SessionView = {
  id: string;
  title?: string | null;
  root: string;
  model: string;
  effort?: string | null;
  policy: string;
  fullAccess: boolean;
  plan: boolean;
  steer?: (value: string) => Promise<void>;
};
export type ReplayBlock = {
  kind: "user" | "assistant" | "notice" | "plan" | "error" | "tool";
  text: string;
};
export type Choice = { label: string; hint?: string; value: string };

export class Terminal implements Interaction {
  protected remoteState?: SessionView;
  #restored?: string;
  editDraft(value: string) {
    this.#restored = value;
  }
  remoteHeader(view: SessionView, replay?: ReplayBlock[]) {
    this.remoteState = view;
    if (replay) {
      this.notice(
        "CordiAct  ·  " +
          line(view.model) +
          "  ·  " +
          line(view.root) +
          "  ·  " +
          line(view.policy),
      );
      for (const block of replay)
        this.notice((block.kind === "user" ? "› " : "  ") + safe(block.text));
    }
  }
  async choose(
    title: string,
    choices: Choice[],
    signal: AbortSignal,
    _current?: string,
  ) {
    const labels = choices.map(
      (c) => line(c.label) + (c.hint ? "  ·  " + line(c.hint) : ""),
    );
    const answer = await this.ask(title, labels, signal);
    if (!answer) return;
    return choices[labels.indexOf(answer)]?.value;
  }
  async overview(
    tasks: Task[],
    signal: AbortSignal,
    _current?: string,
    _refresh?: () => Promise<Task[]>,
  ): Promise<OverviewAction | undefined> {
    const answer = await this.choose(
      "代理指挥中心",
      [
        ...tasks.map((t) => ({
          label: taskName(t),
          hint: statusName(t) + " · " + t.thread.cwd,
          value: t.thread.id,
        })),
        { label: "新建任务", value: "new" },
      ],
      signal,
    );
    if (answer === "new") return { type: "new" };
    const task = tasks.find((t) => t.thread.id === answer);
    if (task) return { type: "open", task };
  }
  readonly args: Args;
  readonly color: boolean;
  #partial = false;
  #streamed = false;
  #history: string[] = [];
  #questions = Promise.resolve<void>(undefined);
  #reported = false;
  #directory?: string;
  canChangeDirectory() {
    return true;
  }
  protected proposal?: string;
  protected inputTokens = 0;
  protected outputTokens = 0;
  async prompt(_signal: AbortSignal) {
    return this.input("\n" + this.accent("  › "));
  }
  protected async pickerSessions(settings: Settings) {
    const rows = await listSessions(settings, 5000, "", !!this.args.v.all);
    return rows
      .filter(
        (r) => this.args.v["include-non-interactive"] || r.source !== "exec",
      )
      .sort(
        (a, b) =>
          b.updatedAt! - a.updatedAt! || b.timestamp.localeCompare(a.timestamp),
      )
      .slice(0, 200);
  }
  async session(settings: Settings, _fork: boolean, signal: AbortSignal) {
    const sessions = await this.pickerSessions(settings);
    if (!sessions.length) {
      this.notice("当前目录没有历史会话");
      return;
    }
    const answer = await this.ask(
      "选择会话，直接回车返回",
      sessions.map(
        (r) =>
          r.id +
          "  " +
          line(r.name ?? r.title ?? "") +
          (this.args.v.all ? "  " + line(r.cwd) : ""),
      ),
      signal,
    );
    return sessions.find((s) => answer?.startsWith(s.id))?.id;
  }
  begin(_input: string, _cancel: () => void) {
    this.proposal = undefined;
  }
  finish() {}
  #inputCancel?: AbortController;
  close() {
    this.#inputCancel?.abort();
  }
  protected account(event: ThreadEvent) {
    if (event.type === "turn.completed") {
      this.inputTokens += event.usage.input_tokens;
      this.outputTokens += event.usage.output_tokens;
    }
    if (event.type === "thread.started") {
      this.inputTokens = 0;
      this.outputTokens = 0;
    }
  }
  constructor(args: Args) {
    this.args = args;
    this.color =
      args.v.color === "always" ||
      (!process.env.NO_COLOR &&
        !!process.stderr.isTTY &&
        args.v.color !== "never");
  }
  get reported() {
    return this.#reported;
  }
  paint(s: string, code: string) {
    return this.color ? "\x1b[" + code + "m" + s + "\x1b[0m" : s;
  }
  muted(s: string) {
    return this.paint(s, "2");
  }
  accent(s: string) {
    return this.paint(s, "1;36");
  }
  #break() {
    if (this.#partial) process.stderr.write("\n");
    this.#partial = false;
  }
  protected async showAgents(agent: Agent, root: boolean) {
    this.notice(agentListing(agent, root));
  }
  protected async showDiff(value: string) {
    this.notice(value);
  }
  notice(s: string) {
    this.#break();
    process.stderr.write(safe(s) + "\n");
  }
  plan(event: import("@cordiact/agent").ProposedPlanEvent) {
    if (event.type === "complete" && this.args.interactive) {
      this.proposal = event.text;
      this.notice("\n◇ 拟议方案\n" + event.text);
    }
  }
  protected canOfferPlan() {
    return true;
  }
  async implementation(agent: Agent, signal: AbortSignal) {
    const { options } = agent.state;
    return this.implementationChoice(
      !!options.planMode,
      !!options.side,
      signal,
    );
  }
  async implementationChoice(
    plan: boolean,
    side: boolean,
    signal: AbortSignal,
  ) {
    const markdown = this.proposal;
    this.proposal = undefined;
    if (!plan || !markdown?.trim() || !this.canOfferPlan()) return;
    const keep = "在当前会话执行";
    const fresh = "只带方案到新会话执行";
    const choices = [keep, ...(!side ? [fresh] : []), "继续规划"];
    const answer = await this.question(
      "是否执行这份方案？",
      choices,
      signal,
      true,
    );
    if (answer === keep) return { fresh: false, markdown };
    if (!side && answer === fresh) return { fresh: true, markdown };
  }
  commandDelta(_id: string, delta: string) {
    process.stderr.write(safe(delta));
    this.#partial = true;
  }
  delta(s: string) {
    if (!this.args.interactive) return;
    if (!this.#streamed) process.stderr.write("\n" + this.accent("◆ "));
    process.stderr.write(safe(s));
    this.#streamed = true;
    this.#partial = true;
  }
  event(event: ThreadEvent) {
    this.account(event);
    if (this.args.v.json) {
      if (event.type === "turn.failed") this.#reported = true;
      process.stdout.write(
        JSON.stringify(jsonEvent(event, this.args.root)) + "\n",
      );
      return;
    }
    switch (event.type) {
      case "turn.started":
        this.#reported = false;
        this.#streamed = false;
        break;
      case "turn.completed":
        this.#break();
        if (this.args.interactive)
          process.stderr.write(
            this.muted(
              `  ${event.usage.input_tokens.toLocaleString()} 输入 · ${event.usage.output_tokens.toLocaleString()} 输出`,
            ) + "\n",
          );
        break;
      case "turn.failed":
        this.#break();
        this.#reported = true;
        process.stderr.write(
          this.paint(safe(event.error.message), "31") + "\n",
        );
        break;
      case "item.updated":
      case "item.completed":
      case "item.started":
        this.#show(event.item, event.type);
        break;
    }
  }
  #show(item: Item, event: string) {
    const start = event === "item.started",
      end = event === "item.completed";
    if (item.type === "agent_message") {
      if (this.args.interactive) {
        if (!this.#streamed) this.notice("\n◆ " + safe(item.text));
        this.#break();
        this.#streamed = false;
      } else if (item.phase === "commentary") this.notice(safe(item.text));
      return;
    }
    this.#break();
    if (item.type === "command_execution") {
      if (start)
        process.stderr.write(this.muted("  $ " + line(item.command)) + "\n");
      if (end && item.userShell && item.exit_code !== -1)
        this.notice("  退出码  " + item.exit_code);
      else if (end && item.status === "failed")
        this.notice(
          "  × " +
            (item.exit_code ?? "已拒绝") +
            " " +
            safe(item.aggregated_output).slice(-640),
        );
    } else if (
      item.type === "file_change" &&
      end &&
      Array.isArray(item.changes)
    ) {
      for (const change of item.changes)
        this.notice(
          "  " +
            (item.status === "failed"
              ? "×"
              : change.kind === "add"
                ? "+"
                : change.kind === "delete"
                  ? "−"
                  : "~") +
            " " +
            relative(this.#directory ?? this.args.root, change.path),
        );
    } else if (item.type === "todo_list" && !end && Array.isArray(item.items)) {
      for (const step of item.items)
        this.notice((step.completed ? "  ✓ " : "  ○ ") + step.text);
    } else if (item.type === "mcp_tool_call" && start)
      this.notice("  ↳ " + item.server + " · " + item.tool);
    else if (item.type === "web_search" && start)
      this.notice("  ⌕ " + item.query);
    else if (item.type === "reasoning" && end && this.args.interactive)
      process.stderr.write(this.muted("  " + line(item.text)) + "\n");
  }
  async input(
    prompt: string,
    signal?: AbortSignal,
  ): Promise<string | undefined> {
    this.#break();
    if (!this.args.interactive) return;
    signal?.throwIfAborted();
    const local = new AbortController();
    this.#inputCancel = local;
    const combined = signal
      ? AbortSignal.any([signal, local.signal])
      : local.signal;
    const rl = createInterface({
      input: process.stdin,
      output: process.stderr,
      terminal: true,
      history: signal ? [] : this.#history.slice(),
      removeHistoryDuplicates: true,
      historySize: 100,
      completer: (value) => [slash.filter((s) => s.startsWith(value)), value],
    });
    rl.on("SIGINT", () => local.abort());
    rl.on("close", () => local.abort());
    // Readline decodes bracketed paste into ordinary keys. Remember its
    // boundary even across reads, so a pasted reply can never confirm.
    let pasted = false;
    const guard = (_value: unknown, key: { name?: string }) => {
      if (key.name === "escape") local.abort();
      if (key.name === "paste-start") pasted = true;
    };
    if (signal) {
      process.stdin.on("keypress", guard);
      process.stderr.write("\x1b[?2004h");
    }
    try {
      const reading = rl.question(prompt, { signal: combined });
      if (!signal && this.#restored) {
        // Restore as one edit, never inject control keys or submit input.
        rl.write(line(this.#restored));
        this.#restored = undefined;
      }
      const answer = await reading;
      if (pasted) {
        this.notice("已忽略粘贴的答复，请手动输入答复");
        return;
      }
      if (!signal && answer.trim() && !sideCommand(answer))
        this.#history = [
          answer,
          ...this.#history.filter((x) => x !== answer),
        ].slice(0, 100);
      return answer;
    } catch (e) {
      if (signal?.aborted) throw aborted();
      if (local.signal.aborted) return;
      throw e;
    } finally {
      if (signal) {
        process.stdin.off("keypress", guard);
        process.stderr.write("\x1b[?2004l");
      }
      if (this.#inputCancel === local) this.#inputCancel = undefined;
      rl.close();
      process.stdin.pause();
    }
  }
  ask(question: string, options: string[], signal: AbortSignal) {
    return this.question(question, options, signal);
  }
  protected async question(
    question: string,
    options: string[],
    signal: AbortSignal,
    _keepTranscript = false,
  ): Promise<string | undefined> {
    if (!this.args.interactive) return;
    const task = this.#questions.then(async () => {
      signal.throwIfAborted();
      this.notice("\n" + question);
      options.forEach((o, i) => this.notice("  " + (i + 1) + ". " + line(o)));
      const answer = await this.input(this.accent("  › "), signal);
      const choice = Number(answer) - 1;
      return options[choice] ?? answer;
    });
    this.#questions = task.then(
      () => {},
      () => {},
    );
    return task;
  }
  reviewMode(stage: "enter" | "exit", value: string) {
    if (stage === "enter" && this.args.interactive)
      this.notice("审查中  " + line(value));
  }
  review({ request, review }: ReviewEvent) {
    if (review.status === "inProgress")
      this.notice("◇ 正在独立审核  " + line(request.title));
    else
      this.notice(
        (review.status === "approved" ? "  ✓ 已批准" : "  × 未批准") +
          "  " +
          line(review.rationale ?? review.status),
      );
  }
  async permissions(req: PermissionRequest, signal: AbortSignal) {
    const reply = await this.ask(
      [
        "◇ 请求额外权限",
        describePermissions(req.permissions),
        req.reason ? "请求理由  " + line(req.reason) : "",
        "输入 turn 允许当前回合，session 允许当前会话，直接回车拒绝",
      ]
        .filter(Boolean)
        .join("\n"),
      [],
      signal,
    );
    const scope = reply?.trim();
    if (scope !== "turn" && scope !== "session") return;
    return { scope: scope as "turn" | "session", permissions: req.permissions };
  }
  async elicit(request: McpInput, signal: AbortSignal) {
    if (!this.args.interactive) return;
    return terminalInput(request, signal, this.ask.bind(this), line);
  }
  async confirmUserCommand(agent: Agent, input: string, signal: AbortSignal) {
    const command = input.slice(1).trim();
    if (!command) throw Error("请在 ! 后输入本地命令");
    if (command !== safe(command))
      throw Error("命令包含无法安全显示的控制字符");
    if (agent.state.options.noEnvironment)
      throw Error("当前会话没有本地执行环境");
    // A model response, a Guardian review or a slash command expansion
    // cannot authorize a direct user command.
    const confirmed = await this.approve(
      {
        kind: "command",
        title: "直接执行本地命令",
        userOnly: true,
        unsandboxed: true,
        detail: agent.state.settings.root + "\n" + command,
        explanation: "命令和输出将加入对话并在后续请求中发送给模型。",
      },
      signal,
    );
    if (!confirmed) {
      this.notice("已取消本地命令");
      return;
    }
    return {
      binary: process.env.CORDIACT_SYSTEM!,
      init: this.args.init,
      command,
    };
  }
  async approve(req: ApprovalRequest, signal: AbortSignal) {
    if (!this.args.interactive) return false;
    const label = req.unsandboxed ? "将允许访问沙盒外的文件与网络" : "操作确认";
    const detail = safe(req.detail);
    const explanation = req.explanation
      ? "\n请求理由  " + line(req.explanation)
      : "";
    // A fresh prompt owns stdin. Approval never derives from piped prompts,
    // model text, the previous input history, or a default selected answer.
    const answer = await this.ask(
      "◇ " +
        label +
        " · " +
        req.title +
        "\n" +
        detail +
        explanation +
        "\n输入 yes 仅允许本次，直接回车拒绝",
      [],
      signal,
    );
    return answer?.trim() === "yes";
  }
  enterSide(owner: Agent, side: Agent) {
    const history = this.#history;
    const input = this.inputTokens;
    const output = this.outputTokens;
    const reported = this.#reported;
    this.#history = [];
    this.inputTokens = this.outputTokens = 0;
    this.#reported = false;
    this.header(side);
    this.notice("临时旁聊 · 参考主会话，不保存记录 · /back 返回");
    return () => {
      this.#history = history;
      this.inputTokens = input;
      this.outputTokens = output;
      this.#reported = reported;
      this.header(owner);
      this.notice("已返回主会话");
    };
  }
  protected clearScreen() {
    if (process.stderr.isTTY && process.env.TERM !== "dumb")
      process.stderr.write("\x1b[3J\x1b[2J\x1b[H");
  }
  startSession(agent: Agent, clear = false) {
    this.inputTokens = this.outputTokens = 0;
    this.proposal = undefined;
    this.#reported = false;
    if (clear) {
      this.#history = [];
      this.clearScreen();
    }
    for (const { usage } of agent.state.history.savedTurns) {
      this.inputTokens += usage?.input_tokens ?? 0;
      this.outputTokens += usage?.output_tokens ?? 0;
    }
    this.header(agent);
  }
  header(agent: Agent) {
    const { settings: c, options } = agent.state;
    this.#directory = c.root;
    process.stderr.write(
      "\n  " +
        this.accent("◆ CordiAct") +
        "   " +
        this.muted("Codex " + assets.codex) +
        "\n",
    );
    process.stderr.write(
      "  " +
        line(options.model) +
        "   " +
        this.muted(line(c.sandbox) + "  ·  " + line(c.approval)) +
        "\n",
    );
    process.stderr.write(
      "  " +
        this.muted(line(c.root)) +
        "\n\n  " +
        this.muted("/help 命令    /model 模型    Ctrl+C 中断") +
        "\n",
    );
  }
  async command(
    agent: Agent,
    value: string,
    signal: AbortSignal,
  ): Promise<string | undefined> {
    const { settings: c, options } = agent.state;
    const [key, ...parts] = value.trim().split(/\s+/);
    const rest = parts.join(" ");
    switch (key) {
      case "/copy":
        await copySelection(this, agent, signal);
        break;
      case "/export":
        await exportTranscript(
          this,
          agent,
          value.trim().slice(key.length).trim(),
          signal,
        );
        break;
      case "/agents":
      case "/subagents":
        await this.showAgents(agent, key === "/agents");
        break;
      case "/init":
        return assets.prompts.init;
      case "/ps": {
        const active = await background(agent.state);
        if (!active.length) this.notice("没有运行中的后台终端");
        for (const task of active)
          this.notice(
            "  #" +
              task.processId +
              "  " +
              line(task.command) +
              (task.cwd === c.root ? "" : "  ·  " + line(task.cwd)),
          );
        break;
      }
      case "/stop":
      case "/clean":
        await clean(agent.state);
        this.notice("已停止当前会话的后台终端");
        break;
      case "/help":
        this.notice("  !命令  手动确认后在沙盒外执行，结果加入后续对话");
        for (const [key, hint] of hints)
          this.notice("  " + key!.padEnd(20) + hint);
        break;
      case "/model":
        if (rest) {
          if (!/^[\w./-]+$/.test(rest)) throw Error("无效模型名称");
          options.model = rest;
          options.effort = undefined;
          this.notice("当前模型  " + modelInfo(rest, c).display_name);
        } else
          for (const m of catalogModels(c).filter(
            (m) => m.visibility === "list",
          ))
            this.notice(
              (m.slug === options.model ? "  ● " : "    ") +
                m.slug +
                "   " +
                m.default_reasoning_level,
            );
        break;
      case "/rename":
        await agent.state.history.name(rest);
        this.notice("会话名  " + rest);
        break;
      case "/rollout": {
        const { history } = agent.state;
        this.notice(
          history.persisted && history.path
            ? "会话日志  " + history.path
            : "当前会话还没有可用的日志文件",
        );
        break;
      }
      case "/usage":
        this.notice(
          "已用 " +
            this.inputTokens.toLocaleString() +
            " 输入 · " +
            this.outputTokens.toLocaleString() +
            " 输出 tokens",
        );
        break;
      case "/pwd":
      case "/cwd":
        this.notice(c.root);
        break;
      case "/memories": {
        const memory = agent.state.memory;
        if (!memory)
          this.notice("长期记忆未启用。使用 --enable memories 在启动时开启。");
        else {
          const m = memory.workspace.config;
          this.notice(
            [
              "记忆 " +
                m.version +
                " · " +
                (m.use_memories ? "使用" : "不使用") +
                " · " +
                (m.generate_memories ? "自动生成" : "不生成"),
              "最短空闲 " +
                m.min_rollout_idle_hours +
                " 小时 · 每次最多 " +
                m.max_rollouts_per_startup +
                " 个会话",
              memory.workspace.root,
            ].join("\n"),
          );
        }
        break;
      }
      case "/effort": {
        const model = modelInfo(options.model, c);
        const levels = model.supported_reasoning_levels.map((r) => r.effort);
        if (!rest)
          this.notice(
            "当前 " +
              (options.effort ??
                c.effort ??
                model.default_reasoning_level ??
                "默认") +
              " · 可选 " +
              levels.join(" / "),
          );
        else if (!levels.includes(rest))
          throw Error("当前模型支持 " + levels.join(" / "));
        else {
          options.effort = rest;
          this.notice("思考强度 " + rest);
        }
        break;
      }
      case "/approve":
      case "/approvals":
      case "/permissions": {
        const profile = key === "/permissions";
        if (rest && rest !== "status") {
          let change: PermissionChange;
          if (profile) {
            const id =
              rest === "workspace-write"
                ? ":workspace"
                : ["danger-full-access", "read-only"].includes(rest)
                  ? ":" + rest
                  : rest;
            if (
              !c.permissions?.profiles.some(
                (row) => row.id === id && row.allowed,
              )
            )
              throw Error("未知或不可用的权限档案  " + id);
            change = { permission_profile: id };
          } else if (rest === "auto_review" || rest === "user") {
            change = {
              reviewer: rest,
              approval: c.approval === "never" ? "on-request" : c.approval,
            };
          } else if (
            ["never", "untrusted", "on-request", "on-failure"].includes(rest)
          ) {
            change = { approval: rest as PermissionChange["approval"] };
          } else
            throw Error(
              "可选 user / auto_review / on-request / untrusted / never",
            );
          const changed = await agent.changePermissions(
            change,
            async (next) => {
              const response = await this.ask(
                [
                  "变更权限 · 当前终端进程内有效，退出后还原",
                  ...describeAccess(next),
                  ...(next.reviewer === "auto_review" &&
                  next.approval !== "never"
                    ? ["独立审核模型可自动批准沙盒外的操作"]
                    : []),
                  "将关闭子代理和后台命令，撤销临时授权",
                  "输入 yes 确认切换，直接回车取消",
                ].join("\n"),
                [],
                signal,
              );
              return !signal.aborted && response?.trim() === "yes";
            },
          );
          if (!changed) {
            this.notice("已保留原权限");
            break;
          }
        }
        this.notice(
          [
            ...describeAccess(c),
            ...agent.state.grants.map(describePermissions),
            ...(!rest && profile
              ? [
                  "可选档案  " +
                    c.permissions?.profiles
                      .filter((row) => row.allowed)
                      .map((row) => row.id)
                      .join("  "),
                ]
              : !rest
                ? ["可选 user / auto_review / on-request / untrusted / never"]
                : []),
          ].join("\n  "),
        );
        break;
      }
      case "/status":
        this.notice(
          [
            `  ${agent.id}\n  ${options.model} · ${c.provider}\n  ${c.permissions?.active?.id ?? c.sandbox} · ${c.approval} · ${c.reviewer ?? "user"}\n  ${c.root}`,
            ...(await usageLines(agent, signal)),
          ].join("\n"),
        );
        break;
      case "/plan":
      case "/default":
        options.planMode = key === "/plan";
        this.notice(options.planMode ? "已切换到规划模式" : "已切换到默认模式");
        return rest;
      case "/goal": {
        const goal = await agent.goal(rest);
        this.notice(
          goal
            ? goal.objective +
                " · " +
                goal.status +
                " · " +
                goal.tokensUsed +
                " tokens"
            : "当前没有目标",
        );
        if (rest && goal?.status === "active")
          return rest === "resume" ? "Resume the active goal." : goal.objective;
        break;
      }
      case "/mcp":
        this.notice(
          c.mcp_servers
            ?.map(
              (row) =>
                row.name +
                "   " +
                row.transport +
                "  " +
                (row.enabled ? "已启用" : "已禁用"),
            )
            .join("\n") || "尚未配置 MCP 服务",
        );
        break;
      case "/trust": {
        const trust = !c.trusted;
        const yes = await this.ask(
          (trust
            ? "允许读取项目中的 AGENTS.md 与技能"
            : "停用项目中的 AGENTS.md 与技能") +
            "\n" +
            c.root +
            "\n输入 yes 确认",
          [],
          signal,
        );
        if (yes?.trim() === "yes") {
          await agent.state.system.call(
            "config/trust",
            { trusted: trust },
            signal,
          );
          c.trusted = trust;
          this.notice(
            trust
              ? "已信任当前目录"
              : "已取消信任。使用 /new 开始新会话，可清除已加载的项目上下文。",
          );
        }
        break;
      }
      case "/plugins":
        this.notice(agent.state.plugins.ids().join("  "));
        break;
      case "/skills":
        this.notice(
          (await agent.skills())
            .map((s) => s.name + "  " + s.description)
            .join("\n") || "当前未加载技能",
        );
        break;
      case "/resume":
        for (const r of await listSessions(c))
          this.notice(r.id + "  " + line(r.name ?? r.title ?? ""));
        break;
      case "/diff": {
        const diff = await gitDiff(agent.state.system, signal);
        if (diff) await this.showDiff(diff);
        else
          this.notice(
            diff === null ? "当前目录不在 Git 工作区" : "工作区没有改动",
          );
        break;
      }
      case "/recap": {
        if (rest) throw Error("/recap 不接受额外参数");
        const recap = await agent.recap(signal);
        this.notice(
          "会话回顾  " +
            safe(recap.summary) +
            (recap.next ? "\n下一步  " + safe(recap.next) : ""),
        );
        break;
      }
      case "/compact":
        await agent.compact(signal);
        this.notice("上下文已压缩");
        break;
      default:
        this.notice("未知命令。输入 /help 查看可用命令。");
    }
  }
  failure(e: unknown) {
    if (!this.#reported) this.notice(errorText(e));
  }
}

function jsonEvent(event: ThreadEvent, root: string): ThreadEvent {
  if (!("item" in event)) return event;
  const item = event.item;
  if (item.type === "file_change" && Array.isArray(item.changes)) {
    return {
      ...event,
      item: {
        ...item,
        changes: item.changes.map((change) => ({
          ...change,
          path_uri:
            change.path_uri ??
            `env://local${resolvePath(root, String(change.path))}`,
        })),
      },
    } as ThreadEvent;
  }
  if (item.type === "command_execution" && item.status === "declined") {
    return { ...event, item: { ...item, status: "failed" } } as ThreadEvent;
  }
  return event;
}
