// Port of OpenAI Codex rust-v0.180.0 tui/src/{app_server_session,app/*}.
// Use the same v2 RPC for a private, daemon or explicit remote connection.
import { resolve } from "node:path";
import type { Thread } from "@codex-v2/Thread";
import type { ThreadReadState } from "@codex-v2/ThreadReadState";
import type { ThreadResumeResponse } from "@codex-v2/ThreadResumeResponse";
import type { UserInput } from "@codex-v2/UserInput";
import {
  System,
  assets,
  appHome,
  record,
  string,
  errorText,
  type Dict,
} from "@cordiact/agent";
import type { Args } from "./args.ts";
import { safe, line, type ReplayBlock, type Terminal } from "./terminal.ts";
import { taskName, type Task } from "./tui/overview.ts";
import { Client } from "./server/client.ts";
import { connected } from "./server/index.ts";
import { pair } from "./server/duplex.ts";
import { Prompts } from "./remote-prompts.ts";
import { runRemoteTurn } from "./remote.ts";
import {
  actions,
  policy,
  turnOptions,
  type Selection,
  type Workspace,
} from "./remote-commands.ts";

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
function textInput(text: string): UserInput {
  return { type: "text", text, text_elements: [] };
}
function replay(t: Thread) {
  const blocks: ReplayBlock[] = [];
  for (const turn of t.turns.slice(-250)) {
    for (const item of turn.items) {
      switch (item.type) {
        case "userMessage": {
          const text = item.content
            .map((v) => {
              if (v.type === "text") return v.text;
              if (v.type === "skill" || v.type === "mention") return v.name;
              return v.type === "audio" || v.type === "localAudio"
                ? "[音频]"
                : "[图片]";
            })
            .join("\n");
          blocks.push({ kind: "user", text: safe(text) });
          break;
        }
        case "agentMessage":
          if (item.text)
            blocks.push({ kind: "assistant", text: safe(item.text) });
          break;
        case "plan":
          blocks.push({ kind: "plan", text: "拟议方案\n" + safe(item.text) });
          break;
        case "commandExecution":
          blocks.push({ kind: "tool", text: "$ " + line(item.command) });
          break;
        case "fileChange":
          blocks.push({
            kind: "tool",
            text: item.changes.map((c) => line(c.path)).join(" · "),
          });
          break;
      }
    }
    if (turn.error)
      blocks.push({ kind: "error", text: safe(turn.error.message) });
  }
  return blocks;
}
async function tasks(client: Client, args: Args, all: boolean) {
  const result: Task[] = [];
  let cursor: string | null = null;
  const seen = new Set<string>();
  do {
    const page: {
      data: Thread[];
      nextCursor?: string;
      readStates?: Record<string, ThreadReadState>;
    } = await client.call("thread/list", {
      cursor,
      limit: 100,
      modelProviders: [],
      sortKey: "updated_at",
      cwd: all || args.v.all ? undefined : args.v.cd,
      sourceKinds: [
        "cli",
        "vscode",
        "appServer",
        ...(all || args.v["include-non-interactive"] ? ["exec"] : []),
      ],
    });
    for (const thread of page.data) {
      if (!thread.parentThreadId && !thread.ephemeral)
        result.push({ thread, read: page.readStates?.[thread.id] });
    }
    cursor = page.nextCursor ?? null;
    if (cursor && seen.has(cursor)) throw Error("repeated thread/list cursor");
    if (cursor) seen.add(cursor);
  } while (cursor);
  return result;
}

async function rewind(current: Workspace) {
  const { client, id: threadId, ui, signal } = current;
  const read = async () =>
    (
      await client.call<{ thread: Thread }>("thread/read", {
        threadId,
        includeTurns: true,
      })
    ).thread;
  const thread = await read();
  if (thread.status.type === "active" || thread.ephemeral)
    throw Error("只能回退空闲的已保存会话");
  const choices = thread.turns.toReversed().flatMap((turn) => {
    const item = turn.items.find((i) => i.type === "userMessage");
    const content = item?.content
      .flatMap((c) => (c.type === "text" ? [c.text] : []))
      .join("\n");
    return content ? [{ label: line(content), value: turn.id, content }] : [];
  });
  if (!choices.length) throw Error("暂无可编辑的历史输入");
  const id = await ui.choose(
    "回退到所选消息之前 · 保留文件改动",
    choices,
    signal,
  );
  const before = choices.find((c) => c.value === id);
  if (!before) return;
  const latest = await read();
  if (
    latest.status.type === "active" ||
    latest.turns.at(-1)?.id !== thread.turns.at(-1)?.id
  )
    throw Error("会话已更新，请重新选择回退位置");
  await client.call("thread/revert", { threadId, beforeTurnId: id });
  const blocks = replay(await read());
  current.diff = undefined;
  current.answer = blocks.findLast(
    (b) => b.kind === "assistant" || b.kind === "plan",
  )?.text;
  ui.remoteHeader(current, blocks);
  ui.editDraft(safe(before.content));
}

async function mark(
  client: Client,
  id: string,
  type: "read" | "unread",
  known?: ThreadReadState | null,
) {
  const read =
    known ??
    (
      await client.call<{ readState: ThreadReadState | null }>("thread/read", {
        threadId: id,
        includeTurns: false,
      })
    ).readState;
  if (read && (type === "unread" || read.firstUnread))
    await client.call("thread/readState/update", {
      threadId: id,
      expectedRevision: read.revision,
      operation: { type },
    });
}

async function overview(
  client: Client,
  args: Args,
  ui: Terminal,
  signal: AbortSignal,
  current?: string,
): Promise<Selection | undefined> {
  const load = () => tasks(client, args, true);
  while (!signal.aborted) {
    const action = await ui.overview(await load(), signal, current, load);
    if (!action || action.type === "new") return action;
    const { task, type } = action;
    const id = task.thread.id;
    if (type === "open") return { type: "resume", id };
    try {
      if (type === "archive") {
        const yes = await ui.ask(
          "归档会话  " + taskName(task) + "\n输入 yes 确认",
          [],
          signal,
        );
        if (yes !== "yes") continue;
        await client.call("thread/archive", { threadId: id });
        if (current === id) return { type: "new" };
      } else await mark(client, id, type, task.read);
    } catch (e) {
      ui.failure(e);
    }
  }
}
async function find(
  client: Client,
  args: Args,
  ui: Terminal,
  signal: AbortSignal,
  target?: string,
) {
  if (target && uuid.test(target)) return target;
  const rows = await tasks(client, args, false);
  if (target) {
    const task =
      target === "last" ? rows[0] : rows.find((t) => t.thread.name === target);
    if (!task) throw Error("找不到会话 " + line(target));
    return task.thread.id;
  }
  if (!rows.length) {
    ui.notice("没有可恢复的会话");
    return;
  }
  return ui.choose(
    "选择会话",
    rows.map((t) => ({
      label: taskName(t),
      hint: line(t.thread.cwd),
      value: t.thread.id,
    })),
    signal,
  );
}

// Never read remote paths on the client. Only explicit -i files on this
// machine are decoded, using the same Rust media checks as a local request.
async function images(args: Args, binary: string, signal: AbortSignal) {
  const parts: UserInput[] = [];
  if (!args.v.image?.length) return parts;
  const system = new System(binary, process.cwd(), appHome());
  try {
    await system.call(
      "initialize",
      {
        interactive: false,
        ignore_user_config: true,
        ignore_rules: true,
        overrides: [],
      },
      signal,
    );
    for (const name of args.v.image) {
      const image = await system.call<{ url?: string }>(
        "image/read",
        { path: resolve(name), user_input: true },
        signal,
      );
      if (!image.url) throw Error("无法读取图片 " + line(name));
      parts.push({ type: "image", url: image.url });
    }
  } finally {
    await system.close();
  }
  return parts;
}

function preferences(args: Args, embedded: boolean) {
  const { v, init } = args;
  const config: Dict = Object.create(null);
  let model = v.model;
  if (!embedded) {
    if (
      v.oss ||
      v.profile ||
      v.provider ||
      v["add-dir"] ||
      v.plugin ||
      v.trust ||
      v.worktree ||
      v["ignore-user-config"] ||
      v["dangerously-bypass-hook-trust"]
    )
      throw Error("请在服务端配置本地提供方、插件、信任和工作目录权限");
    for (const override of init.overrides) {
      const key = override.split("=", 1)[0]!.trim();
      const raw = override.slice(override.indexOf("=") + 1).trim();
      if (
        !override.includes("=") ||
        !/^(model|model_reasoning_effort|model_verbosity|web_search|model_auto_compact_token_limit|features\.[a-z_0-9]+)$/.test(
          key,
        )
      )
        throw Error("远端不支持设置 " + line(key));
      const value = /^("|true$|false$|[-+]?\d)/.test(raw)
        ? JSON.parse(raw)
        : raw.replace(/^'(.*)'$/, "$1");
      if (key === "model") model ??= string(value);
      else config[key] = value;
    }
  }
  return {
    model,
    approvalPolicy: init.approval,
    approvalsReviewer: init.reviewer,
    sandbox: init.sandbox,
    permissions: init.permission_profile,
    config: Object.keys(config).length ? config : undefined,
    serviceTier: v["service-tier"],
    threadSource: v["thread-source"],
    ephemeral: v.ephemeral,
  };
}

async function interact(
  args: Args,
  client: Client,
  ui: Terminal,
  signal: AbortSignal,
  media: UserInput[],
  last: (file: string, result: string) => Promise<void>,
) {
  const requests = new Prompts(ui);
  const defaults = preferences(args, !args.v.remote);
  let state: Workspace | undefined;
  let buffered: [string, Dict][] | undefined;
  let attach: string | undefined;
  let initial = args.positional;
  client.onRequest = (method, p, s) =>
    requests.request(method, p, AbortSignal.any([s, signal]));
  client.onMessage = (method, p) => {
    requests.track(method, p);
    if (buffered && buffered.length < 4096) buffered.push([method, p]);
    if (!state || p.threadId !== state.id) return;
    if (method === "turn/diff/updated") state.diff = string(p.diff);
    if (method === "thread/name/updated")
      state.title = p.threadName == null ? undefined : string(p.threadName);
    if (method === "thread/settings/updated" && record(p.threadSettings)) {
      const changed = p.threadSettings;
      if (typeof changed.model === "string") state.model = changed.model;
      if (typeof changed.effort === "string" || changed.effort === null)
        state.effort = changed.effort;
    }
  };

  async function select(next: Selection) {
    if (!ui.canChangeDirectory()) throw Error("请先发送或清空排队的消息");
    const old = state;
    if (next.type === "overview") {
      const selection = await overview(client, args, ui, signal, old?.id);
      if (!selection) return;
      next = selection;
    }
    if (next.type === "overview") return;
    const id =
      next.type === "new"
        ? undefined
        : await find(client, args, ui, signal, next.id);
    if (next.type !== "new" && !id) return;
    if (next.type === "resume" && id === state?.id) return;
    const method =
      next.type === "fork"
        ? "thread/fork"
        : id
          ? "thread/resume"
          : "thread/start";
    const events: [string, Dict][] = [];
    buffered = events;
    requests.thread = id;
    try {
      const result = await client.call<ThreadResumeResponse>(method, {
        ...defaults,
        threadId: id,
        cwd:
          next.type === "resume"
            ? undefined
            : (next.cwd ?? args.v.cd ?? old?.root),
      });
      const { thread } = result;
      requests.thread = thread.id;
      const view = {
        id: thread.id,
        title: thread.name,
        root: result.cwd,
        model: result.model,
        effort: args.v.effort ?? result.reasoningEffort,
        ...policy(
          result.sandbox,
          result.approvalPolicy,
          result.approvalsReviewer,
        ),
        plan: result.collaborationMode?.mode === "plan",
      };
      state = { ...view, client, ui, signal, select };
      ui.event({ type: "thread.started", thread_id: state.id });
      const blocks = replay(thread);
      state.answer = blocks.findLast(
        (b) => b.kind === "assistant" || b.kind === "plan",
      )?.text;
      ui.remoteHeader(state, blocks);
      const active = thread.turns.findLast((t) => t.status === "inProgress");
      attach = active?.id;
      if (!attach && thread.status.type === "active") {
        const detail = await client.call<{ thread: Thread }>("thread/read", {
          threadId: state.id,
          includeTurns: true,
        });
        attach = detail.thread.turns.findLast(
          (t) => t.status === "inProgress",
        )?.id;
      }
      if (!attach) buffered = undefined;
      if (old && old.id !== state.id)
        await client
          .call("thread/unsubscribe", { threadId: old.id })
          .catch(() => {});
      if (next.type === "new" && next.title)
        await actions(state, "/rename " + next.title);
      if (id && !thread.ephemeral && !attach)
        await mark(client, state.id, "read").catch(() => {});
    } catch (e) {
      requests.thread = state?.id;
      buffered = undefined;
      throw e;
    }
  }
  await select(
    args.command === "agents"
      ? { type: "overview" }
      : args.command === "resume" || args.command === "fork"
        ? { type: args.command, id: args.resume?.id }
        : { type: "new" },
  );
  // Selection is performed through a callback. Keep narrowing local per turn.
  const selected = () => state;
  while (!signal.aborted) {
    const current = selected();
    if (!current) break;
    const following = attach;
    attach = undefined;
    const early = buffered;
    buffered = undefined;
    const input = following ? "" : initial || (await ui.prompt(signal));
    if (input === undefined || ["/exit", "/quit"].includes(input.trim())) break;
    if (!following) initial = "";
    const cancel = new AbortController();
    const stop = () => cancel.abort();
    const active = AbortSignal.any([signal, cancel.signal]);
    process.on("SIGINT", stop);
    try {
      if (!following && input.trim() === "/rewind") {
        await rewind(current);
        continue;
      }
      const command =
        !following && (input.startsWith("/") || input.startsWith("!"));
      const action = command ? await actions(current, input) : { text: input };
      if (!action && !following) continue;
      const { text = "", method, params } = action ?? {};
      ui.begin(following ? "" : input, stop);
      const request = params ?? {
        ...turnOptions(current),
        input: [...media, textInput(text)],
      };
      if (!following) media = [];
      const answer = await runRemoteTurn(
        client,
        ui,
        current.id,
        request,
        active,
        {
          method,
          attach: following,
          early,
          ready(id) {
            current.steer = async (value) => {
              await client.call("turn/steer", {
                threadId: current.id,
                expectedTurnId: id,
                input: [textInput(value)],
              });
            };
          },
        },
      );
      if (answer) current.answer = answer;
      if (args.v["output-last-message"])
        await last(args.v["output-last-message"], answer);
      await mark(client, current.id, "read").catch(() => {});
      const plan = await ui.implementationChoice(current.plan, false, active);
      if (plan) {
        ui.finish();
        if (plan.fresh) {
          await select({ type: "new" });
          const fresh = selected();
          if (!fresh || fresh === current) throw Error("未能打开新的执行会话");
          const prepared = await client.call("thread/prepareApprovedPlan", {
            threadId: fresh.id,
            markdown: plan.markdown,
          });
          initial = string(prepared.prompt);
          fresh.plan = false;
        } else {
          current.plan = false;
          initial = assets.prompts["collaboration/implement"]!;
        }
      }
    } catch (error) {
      if (!cancel.signal.aborted && !signal.aborted) ui.failure(error);
    } finally {
      current.steer = undefined;
      process.off("SIGINT", stop);
      ui.finish();
    }
  }
  const ending = selected();
  if (ending && !args.v.ephemeral)
    ui.notice(
      "继续此会话  cordiact resume " +
        line(ending.id) +
        (args.v.remote ? " --remote " + line(args.v.remote) : ""),
    );
}

export async function workspace(
  args: Args,
  binary: string,
  ui: Terminal,
  signal: AbortSignal,
  last: (file: string, result: string) => Promise<void>,
) {
  if (!args.interactive) throw Error("agents 需要交互式终端");
  const local = new AbortController();
  const combined = AbortSignal.any([signal, local.signal]);
  let client: Client | undefined;
  let server: Promise<void> | undefined;
  let failure: Error | undefined;
  const stop = () => client?.close();
  try {
    if (args.v.remote) {
      client = await Client.open(
        args.v.remote,
        combined,
        args.v["remote-auth-token-env"],
        "cordiact_tui",
      );
    } else {
      const [front, back] = pair();
      client = new Client(front);
      server = connected(args, binary, combined, back).catch((e) =>
        client?.close(e),
      );
      await client.initialize("cordiact_tui");
    }
    signal.throwIfAborted();
    signal.addEventListener("abort", stop, { once: true });
    const live = client;
    void live.disconnected.then((err) => {
      if (!combined.aborted) {
        failure = err;
        local.abort();
        ui.close();
      }
    });
    await interact(
      args,
      live,
      ui,
      combined,
      await images(args, binary, combined),
      last,
    );
    if (failure) throw failure;
  } catch (e) {
    throw Error(errorText(failure ?? e));
  } finally {
    local.abort();
    signal.removeEventListener("abort", stop);
    client?.close();
    await server;
  }
}
