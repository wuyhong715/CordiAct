// TypeScript port of Codex 0.180.0 tui/src/app, chatwidget, resume_picker
// and bottom_pane/chat_composer (Apache-2.0). Only this object owns the TTY.
import { randomUUIDv7 } from "node:crypto";
import { basename } from "node:path";
import {
  assets,
  modelInfo,
  catalogModels,
  proposalParts,
  timeline,
  textOf,
  text,
  aborted,
  errorText,
  type Agent,
  type Settings,
  type ThreadEvent,
  type Item,
  type Content,
  type Usage,
} from "@cordiact/agent";
import { Terminal, safe, line, hints, sideCommand } from "../terminal.ts";
import type { Args } from "../args.ts";
import { Mentions } from "./mentions.ts";
import { Composer } from "./composer.ts";
import { AgentPane } from "./agents.ts";
import { workspaceHints } from "../remote-commands.ts";
import { Overview, type Task } from "./overview.ts";
import type { SessionView, ReplayBlock } from "../terminal.ts";
import { DiffPager } from "./diff-pager.ts";
import { Keys, type Key } from "./keys.ts";
import { render, inputColumns, type Block, type Picker } from "./frame.ts";

export function canUseScreen(args: Args) {
  return (
    args.interactive &&
    !args.v["no-alt-screen"] &&
    !!process.stderr.isTTY &&
    process.env.TERM !== "dumb" &&
    !!process.stderr.columns &&
    !!process.stderr.rows &&
    ["chat", "fork", "resume", "agents"].includes(args.command)
  );
}
type Choice = Picker["items"][number];
type Dialog = {
  title: string;
  choices: Choice[];
  // true keeps the scrollable transcript above a confirmation picker.
  question?: string | true;
  editor: Composer;
  selected: number;
  done: (value?: string) => void;
};
const commands: Choice[] = hints.map(([name, hint]) => ({
  label: name!,
  value: name!.split(" ")[0]!,
  hint,
}));
const modes: Record<string, string> = {
  "read-only": "只读",
  "workspace-write": "工作区写入",
  "danger-full-access": "完全访问",
};
const spinner = Array.from("⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏");

export class Screen extends Terminal {
  readonly #signal: AbortSignal;
  readonly #keys = new Keys((key) => this.#key(key));
  #draft = new Composer();
  readonly #mentions = new Mentions(() => this.#schedule());
  #feed: Block[] = [];
  #queue: string[] = [];
  #steer: string[] = [];
  readonly #tools = new Map<string, Block>();
  #lastFrames: string[] = [];
  #agent?: Agent;
  #started = false;
  #oldRaw = false;
  #nextInput?: (s?: string) => void;
  #dialog?: Dialog;
  #viewer?: { pager: DiffPager | AgentPane | Overview; done: () => void };
  #reading?: AbortController;
  #questions = Promise.resolve();
  #popupIndex = 0;
  #dismissed = false;
  #offset = 0;
  #contentRows = 1;
  #details = false;
  #note = "";
  #hold = 0;
  #exitBy = 0;
  #primedUntil = 0;
  #backtracking = false;
  #running?: () => void;
  #start = 0;
  #status = "";
  #resume = "";
  #failed = false;
  #usage?: Partial<Usage>;
  #stream?: Block;
  #proposal?: Block;
  #summary = "";
  #redraw?: NodeJS.Timeout;
  #tick?: NodeJS.Timeout;
  #blocked = false;
  constructor(args: Args, signal: AbortSignal) {
    super(args);
    this.#signal = signal;
  }
  override get reported() {
    return this.#failed;
  }
  #read = (chunk: string) => this.#keys.write(chunk);
  #stop = () => {
    this.#running?.();
    this.#nextInput?.();
    this.#dialog?.done();
    this.#viewer?.done();
    this.#reading?.abort();
  };
  #resize = () => {
    this.#lastFrames = [];
    this.#render();
  };
  #onDrain = () => {
    this.#blocked = false;
    this.#schedule();
  };
  #exit = () => this.close();
  #open() {
    if (this.#started) return;
    this.#signal.throwIfAborted();
    this.#started = true;
    this.#oldRaw = process.stdin.isRaw;
    process.stdin.setRawMode(true);
    process.stdin.setEncoding("utf8");
    process.stdin.on("data", this.#read);
    process.stdin.on("end", this.#stop);
    process.stderr.on("resize", this.#resize);
    this.#signal.addEventListener("abort", this.#stop, { once: true });
    process.once("exit", this.#exit);
    process.stderr.write("\x1b[?1049h\x1b[?2004h\x1b[2J\x1b[H");
    process.stdin.resume();
    this.#tick = setInterval(() => {
      if (
        this.#running ||
        this.#viewer?.pager instanceof AgentPane ||
        (this.#hold && this.#hold < Date.now())
      )
        this.#schedule();
    }, 140);
    this.#tick.unref();
  }
  override close() {
    if (!this.#started) return;
    this.#started = false;
    this.#stop();
    this.#keys.close();
    this.#mentions.close();
    clearInterval(this.#tick);
    clearTimeout(this.#redraw);
    process.stdin.off("data", this.#read);
    process.stdin.off("end", this.#stop);
    process.stderr.off("resize", this.#resize);
    process.stderr.off("drain", this.#onDrain);
    process.off("exit", this.#exit);
    this.#signal.removeEventListener("abort", this.#stop);
    process.stdin.pause();
    if (process.stdin.isTTY) process.stdin.setRawMode(this.#oldRaw);
    process.stderr.write(
      "\x1b[0m\x1b[?25h\x1b[?2004l\x1b[?1049l" +
        (this.#resume ? this.#resume + "\n" : ""),
    );
  }
  #flash(note: string, ms = 2400) {
    this.#note = note;
    this.#hold = Date.now() + ms;
    this.#schedule();
  }
  #schedule() {
    if (this.#redraw || !this.#started || this.#blocked) return;
    this.#redraw = setTimeout(() => this.#render(), 16);
  }
  #choices(): Picker | undefined {
    const d = this.#dialog;
    if (d) {
      if (d.question && !d.choices.length) return;
      const query = d.editor.value.toLowerCase();
      const items = d.question
        ? d.choices
        : d.choices.filter((c) =>
            (c.label + " " + c.hint + " " + c.value)
              .toLowerCase()
              .includes(query),
          );
      return {
        title: d.title,
        items,
        selected: Math.min(Math.max(0, items.length - 1), d.selected),
      };
    }
    if (this.#dismissed) return;
    const mentions = this.#mentions.pick(
      this.#draft.mention(),
      this.#popupIndex,
    );
    if (mentions) return mentions;
    if (!/^\/[a-z-]*$/i.test(this.#draft.value)) return;
    const items = commands.filter(
      (c) =>
        c.value.startsWith(this.#draft.value) &&
        (!this.remoteState ||
          workspaceHints.some(([name]) => name === c.label)),
    );
    if (!items.length) return;
    return {
      title: "命令",
      items,
      selected: Math.min(this.#popupIndex, items.length - 1),
    };
  }
  #render() {
    clearTimeout(this.#redraw);
    this.#redraw = undefined;
    if (!this.#started || this.#blocked) return;
    // Keep the previous view visible until the new RPC session can accept
    // keystrokes. A transient composer after closing the overview loses input.
    if (
      (this.args.command === "agents" || this.args.v.remote) &&
      !this.#viewer &&
      !this.#dialog &&
      !this.#running &&
      !this.#nextInput
    )
      return;
    const { stderr: out } = process;
    const remote = this.remoteState;
    const agent = this.#agent?.state;
    const c = agent?.settings;
    const o = agent?.options;
    const info = o && modelInfo(o.model, c);
    const model = remote
      ? line(remote.model) + (remote.effort ? " · " + line(remote.effort) : "")
      : o
        ? o.model +
          " · " +
          (o.effort ?? c?.effort ?? info?.default_reasoning_level ?? "默认")
        : "Codex " + assets.codex;
    const columns = out.columns || 80,
      rows = out.rows || 24;
    const dialog = this.#dialog;
    this.#mentions.update(
      this.#agent,
      this.#dismissed || dialog ? undefined : this.#draft.mention(),
    );
    const picker = this.#choices();
    const busy = !!this.#running;
    if (Date.now() > this.#hold) {
      this.#note = "";
      this.#hold = 0;
    }
    const duration = Math.floor((Date.now() - this.#start) / 1000);
    const time =
      duration > 59
        ? Math.floor(duration / 60) + "m " + (duration % 60) + "s"
        : duration + "s";
    const work =
      spinner[Math.floor(Date.now() / 140) % spinner.length] +
      " " +
      (this.#status || "处理中") +
      " · " +
      time;
    const queue = this.#queue.length + this.#steer.length;
    const queued = queue ? "   待发送 " + queue : "";
    const status = dialog
      ? this.#note ||
        (dialog.question
          ? "等待你的决定  ·  PgUp/PgDn 查看详情"
          : "↑↓ 选择　Enter 确认　Esc 取消")
      : this.#note ||
        (this.#offset
          ? "已向上滚动  ·  PgDn 返回"
          : busy
            ? work + queued
            : ((remote?.plan ?? o?.planMode) ? "规划模式" : "默认模式") +
              (this.#details ? "  ·  展开详情" : "") +
              queued);
    const used =
      (this.#usage?.input_tokens ?? 0) + (this.#usage?.output_tokens ?? 0);
    const window = c?.model_context_window ?? info?.context_window;
    const remaining =
      window && used
        ? Math.max(0, 100 - Math.round((used * 100) / window)) + "% 上下文可用"
        : "";
    const tokens = this.inputTokens + this.outputTokens;
    const data = [tokens ? tokens.toLocaleString() + " tokens" : "", remaining]
      .filter(Boolean)
      .join("  ·  ");
    const frame =
      this.#viewer?.pager.render(columns, rows, this.color) ??
      render({
        columns,
        rows,
        color: this.color,
        title: remote
          ? "CordiAct  /  " + line(remote.title || basename(remote.root) || "/")
          : (o?.side ? "CordiAct  /  临时旁聊 · /back 返回" : "CordiAct") +
            (c && !o?.side && columns > 50
              ? "  /  " + (agent?.history.meta.name || basename(c.root) || "/")
              : ""),
        directory: remote ? line(remote.root) : (c?.root ?? this.args.root),
        fullAccess: remote?.fullAccess ?? c?.sandbox === "danger-full-access",
        policy: remote
          ? line(remote.policy)
          : c
            ? (c.permissions?.active?.id ?? modes[c.sandbox] ?? c.sandbox) +
              " · " +
              (c.approval !== "never" && c.reviewer === "auto_review"
                ? "独立审核"
                : c.approval)
            : "",
        model,
        feed: this.#feed,
        composer: dialog?.editor ?? this.#draft,
        status,
        info: dialog ? "" : data,
        footer: dialog
          ? "Enter 确认   Esc 取消"
          : picker
            ? picker.source === "mention"
              ? "↑↓ 选择   Enter / Tab 插入   Esc 关闭"
              : "↑↓ 选择   Tab 补全   Enter 使用   Esc 关闭"
            : busy
              ? "Esc 中断   Enter 补充   Tab 排队   PgUp 回看"
              : "/ 命令   Ctrl+R 历史   Shift+Tab 模式   Ctrl+T 详情   Esc Esc 回退   Ctrl+D 退出",
        hint: dialog
          ? dialog.question
            ? "输入答复"
            : "搜索"
          : busy
            ? "补充当前任务，或按 Tab 排队"
            : "描述要完成的编程任务，或输入 / 查看命令",
        picker,
        question: dialog?.question === true ? undefined : dialog?.question,
        expanded: this.#details,
        offset: this.#offset,
      });
    if ("contentRows" in frame && typeof frame.contentRows === "number")
      this.#contentRows = frame.contentRows;
    let buffer = "";
    for (const [i, value] of frame.output.entries()) {
      if (value !== this.#lastFrames[i])
        buffer += "\x1b[" + (i + 1) + ";1H\x1b[2K" + value;
    }
    this.#lastFrames = frame.output;
    buffer += "\x1b[" + (frame.y + 1) + ";" + (frame.x + 1) + "H";
    if (!out.write("\x1b[?25l" + buffer + (this.#viewer ? "" : "\x1b[?25h"))) {
      this.#blocked = true;
      out.once("drain", this.#onDrain);
    }
  }

  #key(key: Key) {
    if (!this.#started || this.#signal.aborted) return;
    this.#schedule();
    if (this.#viewer) {
      const { pager, done } = this.#viewer;
      // Printable keystrokes may share one PTY read. Only the composer
      // inserts them as a group. Bracketed paste stays a single event.
      if (key.name === "text") {
        for (const value of key.value ?? "") {
          if (pager.handle({ name: "text", value })) {
            done();
            break;
          }
        }
      } else if (pager.handle(key)) done();
      return;
    }
    if (this.#reading) {
      if (key.name === "ctrl-c" || key.name === "escape") this.#reading.abort();
      return;
    }
    let name = key.name;
    if (name !== "escape") this.#primedUntil = 0;
    if (this.#backtracking) {
      if (name === "left") name = "down";
      if (name === "right") name = "up";
    }
    const dialog = this.#dialog;
    const editor = dialog?.editor ?? this.#draft;
    const choices = this.#choices();
    const selected = choices?.items[choices.selected];
    const busy = !!this.#running;
    if (name === "overflow") return this.#flash("粘贴内容过长");
    if (name === "ctrl-l") return this.#resize();
    if (name === "page-up" || name === "page-down") {
      const step = Math.max(1, this.#contentRows - 1);
      this.#offset = Math.max(
        0,
        this.#offset + (name === "page-up" ? step : -step),
      );
      return;
    }
    if (!dialog || !dialog.question) this.#offset = 0;
    if (
      dialog &&
      (name === "ctrl-c" || name === "escape" || name === "ctrl-d")
    ) {
      dialog.done();
      return;
    }
    if (
      choices?.items.length &&
      ["up", "down", "backtab", "ctrl-p", "ctrl-n"].includes(name)
    ) {
      const up = ["up", "backtab", "ctrl-p"].includes(name);
      const index =
        (choices.selected + (up ? -1 : 1) + choices.items.length) %
        choices.items.length;
      if (dialog) dialog.selected = index;
      else this.#popupIndex = index;
      return;
    }
    if (dialog) {
      if (dialog.question && name === "paste")
        return this.#flash("请手动输入答复");
      if (name === "enter") {
        const reply = editor.value.trim();
        if (dialog.question) {
          const item = dialog.choices[Number(reply) - 1];
          dialog.done(item?.value ?? (reply || selected?.value));
        } else if (selected) dialog.done(selected.value);
        else this.#flash("没有可选择的结果");
      } else if (name !== "newline") {
        editor.handle(key, inputColumns(process.stderr.columns));
        dialog.selected = 0;
      }
      return;
    }
    if (name === "escape" || name === "ctrl-c") {
      if (choices?.source === "mention" && name === "escape") {
        this.#dismissed = true;
        return;
      }
      if (busy) {
        this.#running!();
        this.#flash("正在中断");
        return;
      }
      if (choices) {
        this.#dismissed = true;
        return;
      }
      if (name === "ctrl-c") {
        if (editor.value) {
          editor.set("");
          this.#flash("草稿已清空");
          return;
        }
        if (this.#exitBy > Date.now()) {
          this.#nextInput?.();
          return;
        }
        this.#exitBy = Date.now() + 1800;
        return this.#flash("再按一次 Ctrl+C 退出", 1800);
      }
      if (!editor.value && this.#nextInput) {
        if (this.#primedUntil > Date.now()) {
          this.#primedUntil = 0;
          this.#nextInput("/rewind");
        } else {
          this.#primedUntil = Date.now() + 3000;
          this.#flash("再按 Esc 编辑之前的消息", 3000);
        }
      }
      return;
    }
    this.#exitBy = 0;
    if (name === "ctrl-d" && !editor.value) {
      if (busy) this.#running!();
      else this.#nextInput?.();
      return;
    }
    if (name === "ctrl-t") {
      this.#details = !this.#details;
      return;
    }
    if (name === "ctrl-r") {
      const items = editor.history.map((value, i) => ({
        label: line(value),
        hint: String(i + 1),
        value,
      }));
      if (!items.length) return this.#flash("暂无输入历史");
      // Apply a recalled draft before decoding the next key in this read.
      void this.#choose(
        "搜索输入历史",
        items,
        this.#signal,
        undefined,
        undefined,
        (v) => editor.set(v),
      ).catch(() => {});
      return;
    }
    if (name === "backtab" && this.remoteState && !busy) {
      this.remoteState.plan = !this.remoteState.plan;
      return;
    }
    if (name === "backtab" && this.#agent && !busy) {
      this.#agent.state.options.planMode = !this.#agent.state.options.planMode;
      return;
    }
    if (name === "enter" || name === "tab") {
      if (choices?.source === "mention") {
        if (selected) editor.acceptMention(selected.value);
        this.#dismissed = true;
        this.#popupIndex = 0;
        this.#mentions.close();
        if (selected || name === "tab") return;
      }
      if (
        choices &&
        selected &&
        (name === "tab" || selected.value !== editor.value)
      ) {
        editor.set(selected.value + (name === "tab" ? " " : ""));
        this.#dismissed = true;
        if (name === "tab") return;
      }
      if (!editor.value.trim()) return;
      if (!this.#nextInput && !busy) return;
      if (busy && /^\/(?:cd|worktree)(?:\s|$)/.test(editor.value.trim()))
        return this.#flash("请等待主会话空闲后再切换目录");
      const value = editor.submit(!sideCommand(editor.value));
      this.#dismissed = false;
      this.#popupIndex = 0;
      this.#hold = 0;
      if (busy) {
        const agent = this.#agent;
        const active = agent?.shellTurnId;
        if (
          this.remoteState?.steer &&
          name === "enter" &&
          !value.trimStart().startsWith("/") &&
          !value.startsWith("!")
        ) {
          const thread = this.remoteState;
          void thread.steer!(value)
            .then(() => {
              if (this.remoteState === thread)
                this.#append({ kind: "user", text: value });
            })
            .catch((e) =>
              this.notice("未能追加输入，请重新发送  " + errorText(e)),
            );
          return;
        }
        if (agent && active && name === "enter" && value.startsWith("!")) {
          void this.confirmUserCommand(agent, value, this.#signal)
            .then((request) => {
              if (!request) return;
              if (this.#agent !== agent || agent.shellTurnId !== active)
                return this.notice("原回合已结束，命令未执行");
              agent.attachUserCommand(request, active);
            })
            .catch((e) => this.notice(errorText(e)));
          return;
        }
        if (
          name === "enter" &&
          this.#agent &&
          ["/agents", "/subagents", "/ps", "/stop", "/clean"].includes(
            value.trim(),
          )
        ) {
          void this.command(this.#agent, value, this.#signal).catch((e) =>
            this.notice(errorText(e)),
          );
          return;
        }
        if (
          name === "tab" ||
          value.trimStart().startsWith("/") ||
          value.startsWith("!")
        )
          this.#queue.push(value);
        else this.#steer.push(value);
        this.#flash(name === "tab" ? "已加入下一轮" : "已等待发送");
      } else this.#nextInput?.(value);
      return;
    }
    if (key.name === "text" && key.value === "?" && !editor.value) {
      this.#flash(
        "Ctrl+J 换行　Ctrl+U 删至行首　Ctrl+K 删至行尾　Ctrl+Y 粘贴",
        6000,
      );
      return;
    }
    this.#dismissed = false;
    this.#popupIndex = 0;
    editor.handle(key, inputColumns(process.stderr.columns));
  }

  async #choose(
    title: string,
    choices: Choice[],
    signal: AbortSignal,
    question?: string | true,
    current?: string,
    onPick?: (value: string) => void,
  ) {
    signal.throwIfAborted();
    this.#open();
    if (question && this.#dialog && !this.#dialog.question) this.#dialog.done();
    if (this.#dialog) throw Error("已有待答复的问题");
    return new Promise<string | undefined>((resolve, reject) => {
      const cancel = () => done();
      const done = (answer?: string) => {
        if (this.#dialog?.done !== done) return;
        signal.removeEventListener("abort", cancel);
        this.#dialog = undefined;
        this.#offset = 0;
        this.#hold = 0;
        this.#schedule();
        if (signal.aborted) reject(aborted());
        else {
          if (answer !== undefined) onPick?.(answer);
          resolve(answer);
        }
      };
      this.#dialog = {
        title,
        choices,
        editor: new Composer(),
        selected: Math.max(
          0,
          choices.findIndex((r) => r.value === current),
        ),
        question,
        done,
      };
      signal.addEventListener("abort", cancel, { once: true });
      this.#offset = 0;
      this.#hold = 0;
      this.#render();
    });
  }
  protected override async question(
    question: string,
    options: string[],
    signal: AbortSignal,
    keepTranscript = false,
  ) {
    // A live overview must never hide a new approval or question.
    this.#viewer?.done();
    const task = this.#questions.then(() =>
      this.#choose(
        keepTranscript ? line(question) : "选择答案或直接输入",
        options.map((value, i) => ({
          label: i + 1 + ". " + line(value),
          value,
        })),
        signal,
        keepTranscript || safe(question),
      ),
    );
    this.#questions = task.then(
      () => {},
      () => {},
    );
    return task;
  }
  override async prompt(signal: AbortSignal) {
    if (signal.aborted) return;
    this.#open();
    const next = this.#queue.shift();
    if (next !== undefined) return next;
    return new Promise<string | undefined>((resolve) => {
      this.#nextInput = (s) => {
        this.#nextInput = undefined;
        resolve(s);
      };
      this.#render();
    });
  }
  override async choose(
    title: string,
    choices: Choice[],
    signal: AbortSignal,
    current?: string,
  ) {
    return this.#choose(title, choices, signal, undefined, current);
  }
  override async overview(
    tasks: Task[],
    signal: AbortSignal,
    current?: string,
    refresh?: () => Promise<Task[]>,
  ) {
    signal.throwIfAborted();
    this.#open();
    const pane = new Overview(tasks, current);
    let busy = false;
    const tick = refresh
      ? setInterval(() => {
          if (busy || signal.aborted || this.#viewer?.pager !== pane) return;
          busy = true;
          void refresh()
            .then(
              (data) => pane.update(data),
              (e) => {
                pane.error = errorText(e);
              },
            )
            .finally(() => {
              busy = false;
              this.#schedule();
            });
        }, 2000)
      : undefined;
    try {
      await this.#openViewer(pane);
      return pane.action;
    } finally {
      clearInterval(tick);
    }
  }
  override editDraft(value: string) {
    this.#draft.set(value);
    this.#flash("已回退对话，工作区文件未变");
  }
  override remoteHeader(view: SessionView, replay?: ReplayBlock[]) {
    this.#open();
    this.remoteState = view;
    if (replay) {
      this.#stream = undefined;
      this.#tools.clear();
      this.#feed.length = 0;
      this.#usage = undefined;
      this.#offset = 0;
      this.#draft = new Composer();
      for (const block of replay) {
        this.#append(block);
        if (block.kind === "user") this.#draft.history.unshift(block.text);
      }
      this.#draft.history = [...new Set(this.#draft.history)].slice(0, 100);
    }
    this.#render();
  }
  override async session(c: Settings, fork: boolean, signal: AbortSignal) {
    const sessions = await this.pickerSessions(c);
    const choices = sessions.map((r) => ({
      label: r.name || r.title || r.id,
      hint:
        new Date(r.updatedAt! * 1000)
          .toISOString()
          .slice(0, 16)
          .replace("T", " ") +
        " · " +
        r.model +
        (this.args.v.all ? " · " + r.cwd : ""),
      value: r.id,
    }));
    if (!choices.length) {
      this.notice("当前目录没有历史会话");
      return;
    }
    return this.#choose(
      fork ? "选择要分叉的会话" : "继续会话",
      choices,
      signal,
    );
  }

  protected override async showAgents(agent: Agent, root: boolean) {
    const pane = new AgentPane(agent, root);
    for (;;) {
      await this.#openViewer(pane);
      const member = pane.takeFollowUp();
      if (!member) return;
      const input = await this.ask(
        "跟进 " + member.path + " · 输入新任务，留空返回",
        [],
        this.#signal,
      );
      if (input?.trim() && !this.#signal.aborted)
        agent.state.group.direct(member.id, input, randomUUIDv7());
    }
  }
  protected override async showDiff(value: string) {
    return this.#openViewer(new DiffPager(value));
  }
  async #openViewer(pager: DiffPager | AgentPane | Overview) {
    this.#signal.throwIfAborted();
    if (this.#dialog || this.#viewer) return;
    const pending = Promise.withResolvers<void>();
    this.#viewer = { pager, done: pending.resolve };
    this.#schedule();
    await pending.promise;
    this.#viewer = undefined;
    this.#schedule();
  }
  override async command(agent: Agent, value: string, signal: AbortSignal) {
    const options = agent.state.options;
    const key = value.trim();
    if (key === "/diff" || key === "/recap") {
      this.#reading = new AbortController();
      this.#flash(
        key === "/diff"
          ? "读取工作区差异  ·  Esc 取消"
          : "正在生成回顾  ·  Esc 取消",
        30000,
      );
      try {
        return await super.command(
          agent,
          value,
          AbortSignal.any([signal, this.#reading.signal]),
        );
      } catch (error) {
        if (!this.#reading.signal.aborted) throw error;
        this.notice(key === "/diff" ? "已取消查看差异" : "已取消会话回顾");
        return;
      } finally {
        this.#reading = undefined;
        this.#flash("", 0);
      }
    }
    if (key === "/rewind") {
      const { history } = agent.state;
      if (!history.path) throw Error("临时会话不支持回退");
      const choices = (await history.turns()).toReversed().flatMap((t) => {
        const input = t.messages[0];
        if (input?.role !== "user") return [];
        const label = line(textOf(input));
        return label ? [{ label, value: t.id }] : [];
      });
      if (!choices.length) {
        this.#flash("暂无可编辑的历史输入");
        return;
      }
      this.#backtracking = true;
      try {
        const id = await this.#choose(
          "回退到所选消息之前 · 保留文件改动",
          choices,
          signal,
        );
        if (!id) return;
        signal.throwIfAborted();
        const draft = await agent.revert(id);
        this.#agent = undefined;
        this.#draft.history = [];
        this.#queue.length = 0;
        this.#steer.length = 0;
        this.startSession(agent);
        this.#draft.set(textOf(draft));
        this.#flash(
          draft.content?.some((c) => c.type === "input_image")
            ? "已回退 · 请重新附加图片"
            : "已回退对话，工作区文件未变",
        );
      } finally {
        this.#backtracking = false;
      }
      return;
    }
    if (key === "/permissions" || key === "/approve" || key === "/approvals") {
      const c = agent.state.settings;
      const profiles = key === "/permissions";
      const builtin: Record<string, string> = {
        ":read-only": "只读 · 禁止写入",
        ":workspace": "允许写入工作区和临时目录",
        ":danger-full-access": "完全访问 · 关闭沙盒",
      };
      const choices: Choice[] = [
        {
          label: "查看当前权限",
          hint: (c.permissions?.active?.id ?? c.sandbox) + " · " + c.approval,
          value: "status",
        },
        ...(profiles
          ? (c.permissions?.profiles ?? [])
              .filter((p) => p.allowed)
              .map((p) => ({
                label: (c.permissions?.active?.id === p.id ? "● " : "") + p.id,
                hint: p.description || builtin[p.id] || "自定义档案",
                value: p.id,
              }))
          : [
              { label: "人工审批", value: "user", hint: "由你确认每次审批" },
              {
                label: "独立模型审核",
                value: "auto_review",
                hint: "交由 Guardian 评估风险",
              },
              {
                label: "按需请求",
                value: "on-request",
                hint: "仅在需要时发起审批",
              },
              {
                label: "严格审批",
                value: "untrusted",
                hint: "非受信任命令须经确认",
              },
              { label: "禁止请求", value: "never", hint: "拒绝额外授权" },
            ]),
      ];
      const selected = await this.#choose(
        profiles ? "选择权限档案" : "选择审批方式",
        choices,
        signal,
      );
      if (!selected) return;
      value = key + " " + selected;
    }
    if (key === "/model" || key === "/effort") {
      const model = modelInfo(options.model, agent.state.settings);
      const choices =
        key === "/model"
          ? catalogModels(agent.state.settings)
              .filter(
                (m) => m.visibility === "list" || m.slug === options.model,
              )
              .map((m) => ({
                label: (m.slug === options.model ? "● " : "  ") + m.slug,
                hint: m.default_reasoning_level,
                value: m.slug,
              }))
          : model.supported_reasoning_levels.map((level) => ({
              label: level.effort,
              hint: level.description,
              value: level.effort,
            }));
      const selected = await this.#choose(
        key === "/model" ? "选择模型" : "选择思考强度",
        choices,
        signal,
        undefined,
        key === "/model"
          ? options.model
          : (options.effort ??
              agent.state.settings.effort ??
              model.default_reasoning_level),
      );
      if (!selected) return;
      value = key + " " + selected;
    }
    if (key === "/help")
      this.notice(
        "快捷键  Ctrl+J 换行 · Ctrl+R 历史 · Ctrl+T 详情 · Ctrl+D 退出\n补全  @ 文件 · $ 技能 · Tab 插入 · Esc 取消\n运行中  Enter 补充 · Tab 排队 · Esc 中断",
      );
    return super.command(agent, value, signal);
  }
  #append(block: Block) {
    this.#feed.push(block);
    if (this.#feed.length > 1200) this.#feed.splice(0, 200);
    this.#schedule();
    return block;
  }
  override enterSide(owner: Agent, side: Agent) {
    const draft = this.#draft;
    const feed = this.#feed;
    const queue = this.#queue;
    const steer = this.#steer;
    const usage = this.#usage;
    const offset = this.#offset;
    const details = this.#details;
    this.#draft = new Composer();
    this.#feed = [];
    this.#queue = [];
    this.#steer = [];
    this.#exitBy = this.#primedUntil = this.#hold = 0;
    const restore = super.enterSide(owner, side);
    return () => {
      this.#agent = owner;
      this.#draft = draft;
      this.#feed = feed;
      this.#queue = queue;
      this.#steer = steer;
      this.#usage = usage;
      this.#offset = offset;
      this.#details = details;
      this.#exitBy = this.#primedUntil = this.#hold = 0;
      this.#failed = false;
      restore();
    };
  }
  protected override clearScreen() {
    // The alternate screen belongs to CordiAct. Leave the outer terminal
    // scrollback alone and repaint every row in the new conversation.
    this.#lastFrames = [];
    this.#draft.history = [];
    this.#details = false;
    this.#hold = this.#primedUntil = this.#exitBy = 0;
  }
  override header(agent: Agent) {
    this.#open();
    if (this.#agent !== agent) {
      this.#agent = agent;
      this.#stream = undefined;
      this.#tools.clear();
      this.#feed.length = 0;
      this.#usage = undefined;
      this.#offset = 0;
      for (const t of agent.state.history.savedTurns.slice(-250)) {
        for (const { message: item, activity } of timeline(t)) {
          if (activity) {
            this.#show(activity, true);
            continue;
          }
          if (!item) continue;
          if (item.role !== "assistant" && item.role !== "user") continue;
          const value = textOf(item);
          if (!value) continue;
          if (t.planMode && item.role === "assistant") {
            const { visible, plan } = proposalParts(value);
            if (visible.trim())
              this.#append({ kind: "assistant", text: visible });
            if (plan !== undefined)
              this.#append({ kind: "plan", text: "拟议方案\n" + plan });
          } else this.#append({ kind: item.role, text: value });
          if (item.role === "user") this.#draft.history.unshift(value);
        }
        if (t.usage) this.#usage = t.usage;
        if (t.error) this.#append({ kind: "error", text: t.error });
      }
      this.#draft.history = [...new Set(this.#draft.history)].slice(0, 100);
    }
    this.#render();
  }
  override canChangeDirectory() {
    return (
      !this.#queue.length &&
      !this.#steer.length &&
      !this.#running &&
      !this.#dialog &&
      !this.#viewer
    );
  }
  protected override canOfferPlan() {
    return (
      !this.#queue.length &&
      !this.#steer.length &&
      !this.#dialog &&
      !this.#viewer &&
      !this.#draft.value
    );
  }
  override begin(value: string, cancel: () => void) {
    super.begin(value, cancel);
    this.#hold = 0;
    this.#start = Date.now();
    this.#status = "思考中";
    this.#running = cancel;
    this.#failed = false;
    this.#offset = 0;
    if (value) this.#append({ kind: "user", text: value });
  }
  override finish() {
    this.#running = undefined;
    this.#status = "";
    this.#stream = undefined;
    this.#tools.clear();
    if (this.#steer.length) this.#queue.unshift(...this.#steer.splice(0));
    this.#schedule();
  }
  drain(): Content[][] {
    return this.#steer.splice(0).map((value) => {
      this.#append({ kind: "user", text: value });
      return [text(value)];
    });
  }
  override notice(value: string) {
    if (!this.#started) {
      super.notice(value);
      return;
    }
    if (value.startsWith("继续此会话  cordiact resume ")) {
      this.#resume = line(value);
      return;
    }
    this.#append({ kind: "notice", text: safe(value) });
  }
  override failure(e: unknown) {
    if (!this.#failed) this.#append({ kind: "error", text: errorText(e) });
    this.#failed = false;
  }
  summary(event: import("@cordiact/agent").SummaryEvent) {
    if (event.type === "delta") {
      this.#summary = (this.#summary + event.text).slice(0, 512);
      const heading = line(this.#summary.split("\n")[0]).replace(/\*\*/g, "");
      if (heading) this.#status = heading;
    } else {
      this.#summary = "";
      this.#status = "思考中";
    }
    this.#schedule();
  }
  override plan(event: import("@cordiact/agent").ProposedPlanEvent) {
    this.#status = "整理方案";
    this.#proposal ??= this.#append({ kind: "plan", text: "拟议方案\n" });
    this.#proposal.cache = undefined;
    if (event.type === "delta") this.#proposal.text += event.text;
    if (event.type === "complete") {
      this.proposal = event.text;
      this.#proposal.text = "拟议方案\n" + event.text;
      this.#proposal = undefined;
      this.#status = "思考中";
    }
    this.#schedule();
  }
  override commandDelta(id: string, delta: string) {
    const block = this.#tools.get(id);
    if (block) {
      block.text = (block.text + safe(delta)).slice(-16000);
      block.cache = undefined;
      this.#schedule();
    }
  }
  override delta(value: string) {
    this.#status = "输出中";
    this.#stream ??= this.#append({ kind: "assistant", text: "" });
    this.#stream.text += value;
    this.#stream.cache = undefined;
    this.#schedule();
  }
  override event(event: ThreadEvent, meta?: { lastUsage?: Partial<Usage> }) {
    this.account(event);
    if (
      event.type === "turn.started" ||
      event.type === "turn.completed" ||
      event.type === "turn.failed"
    )
      this.#proposal = undefined;
    if (meta?.lastUsage) this.#usage = meta.lastUsage;
    switch (event.type) {
      case "turn.started":
        this.#failed = false;
        this.#status = "思考中";
        break;
      case "turn.completed":
        this.#stream = undefined;
        break;
      case "turn.failed":
        this.#failed = true;
        this.#append({ kind: "error", text: event.error.message });
        this.#stream = undefined;
        break;
      case "item.started":
      case "item.updated":
      case "item.completed":
        this.#show(event.item, event.type === "item.completed");
        break;
    }
    this.#schedule();
  }
  #show(item: Item, done: boolean) {
    if (item.type === "agent_message") {
      if (this.#stream) {
        this.#stream.text = String(item.text);
        this.#stream.cache = undefined;
      } else this.#append({ kind: "assistant", text: String(item.text) });
      this.#stream = undefined;
      this.#status = "思考中";
      return;
    }
    if (item.type === "reasoning" && done) {
      this.#append({ kind: "detail", text: String(item.text) });
      return;
    }
    let block = this.#tools.get(item.id);
    const failed = item.status === "failed" || item.success === false;
    const mark = done ? (failed ? "× " : "✓ ") : "";
    let label = "",
      detail = "";
    switch (item.type) {
      case "command_execution":
        label = line(item.command);
        detail = String(item.aggregated_output ?? "").slice(-16000);
        if (done && item.exit_code != null)
          label += "  ·  " + String(item.exit_code);
        break;
      case "file_change":
        if (Array.isArray(item.changes))
          label = item.changes
            .map((v) => line(v.kind) + " " + line(v.path))
            .join("\n");
        break;
      case "mcp_tool_call":
        label = line(item.server) + " / " + line(item.tool);
        break;
      case "tool_call":
        label = line(item.tool);
        break;
      case "collab_tool_call":
        label = "子代理  " + line(item.tool);
        break;
      case "web_search":
        label = "搜索  " + line(item.query);
        break;
      case "todo_list":
        if (Array.isArray(item.items))
          label = item.items
            .map((t) => (t.completed ? "✓ " : "○ ") + line(t.text))
            .join("\n");
        break;
      default:
        return;
    }
    if (!label) return;
    if (!block) {
      block = this.#append({
        kind: item.type === "todo_list" ? "plan" : "tool",
        text: "",
      });
      this.#tools.set(item.id, block);
    }
    block.text = item.userShell
      ? mark + label + "\n" + safe(detail)
      : mark + label + (failed && detail ? "\n" + detail.slice(-360) : "");
    block.tone = failed ? "error" : undefined;
    block.detail = item.userShell ? undefined : detail;
    block.cache = undefined;
    this.#status = done ? "思考中" : "运行中  " + line(label).slice(0, 46);
  }
}
