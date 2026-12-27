// Adapted from OpenAI Codex rust-v0.180.0 exec/src/worktree.rs and
// tui/src/{worktree_startup,worktree_browser,chatwidget/worktree_picker}.rs.
import { realpath } from "node:fs/promises";
import { resolve, sep } from "node:path";
import {
  System,
  findSession,
  savedSession,
  type Settings,
  type Agent,
  type Resume,
} from "@cordiact/agent";
import type { Terminal } from "./terminal.ts";
import type { Args } from "./args.ts";
import { copy } from "./transcript.ts";

type Checkout = {
  root: string;
  cwd: string;
  sourceRoot: string;
  sourceCwd: string;
  headSha: string;
  branch: string | null;
};
type Entry = {
  checkout: Checkout;
  invalidOwner: boolean;
  owner: string | null;
};

export class PendingCheckout {
  #bound = false;
  constructor(readonly checkout: Checkout) {}
  async bind(agent: Agent) {
    if (!agent.state.history.path) throw Error("工作树需要可保存的会话");
    await agent.state.history.flush();
    await agent.state.system.call("worktree/bind", {
      root: this.checkout.root,
      threadId: agent.id,
    });
    this.#bound = true;
  }
  recovery(terminal: Terminal) {
    if (!this.#bound)
      terminal.notice(
        "未完成会话绑定，已保留工作树  " +
          this.checkout.root +
          "\n确认没有会话使用后，可在源仓库执行 git worktree remove <工作树路径>。",
      );
  }
}

export function resumeSelection(args: Args, resume: Resume) {
  return {
    ...resume,
    crossRoot:
      args.v.all ||
      resume.crossRoot ||
      (!args.v.last && (args.exec || !!args.v.worktree || !!args.resume)),
    literalName: !args.v.last,
    startIfMissing: args.exec && !resume.fork,
    interactiveOnly:
      args.interactive && !!args.v.last && !args.v["include-non-interactive"],
  };
}

// Resolve --last against the source directory exactly once. A new checkout
// must never change what --last refers to or reinterpret an added directory.
export async function launchDirectory(
  args: Args,
  binary: string,
  home: string,
  terminal: Terminal,
  signal: AbortSignal,
) {
  const { v } = args;
  if (!args.resume && !v.worktree) return;
  if (!args.resume && args.command === "fork") {
    const selector = new System(binary, args.root, home);
    try {
      const settings = await selector.call<Settings>(
        "initialize",
        args.init,
        signal,
      );
      const id = await terminal.session(settings, true, signal);
      if (!id) return false;
      args.resume = { id, fork: true };
    } finally {
      await selector.close();
    }
  }
  if (args.resume) {
    const match = await findSession(
      { root: args.root, home },
      resumeSelection(args, args.resume),
    );
    if (!match && args.resume.fork) throw Error("找不到要分叉的会话");
    if (match) {
      args.resume = { id: match.id, fork: args.resume.fork, crossRoot: true };
      if (!v.cd) args.root = await realpath(match.cwd);
    }
  }
  if (!v.worktree) return;
  args.init.add_dir = args.init.add_dir?.map((dir) => resolve(dir));
  const source = new System(binary, args.root, home);
  try {
    const config = await source.call<Settings>("initialize", args.init, signal);
    if (config.history === "none") throw Error("--worktree 需要可保存的会话");
    signal.throwIfAborted();
    // Wait through allocation even when interrupted so recovery can name the
    // retained checkout. The next operation observes the cancellation.
    const tree = await source.call<Checkout>("worktree/create", {});
    args.root = tree.cwd;
    return new PendingCheckout(tree);
  } finally {
    await source.close();
  }
}

export type SwitchCheckout = {
  path: string;
  pending?: PendingCheckout;
  owner?: string;
  fresh?: boolean;
  name?: string;
};
export async function pickWorktree(
  current: Agent,
  terminal: Terminal,
  signal: AbortSignal,
  mode?: "new" | "fork",
  name?: string,
): Promise<SwitchCheckout | undefined> {
  const { settings, system } = current.state;
  const action = mode
    ? mode === "new"
      ? "新建对话"
      : "继续当前对话"
    : await terminal.ask(
        "工作树",
        ["继续当前对话", "新建对话", "浏览工作树"],
        signal,
      );
  if (action === "继续当前对话" || action === "新建对话") {
    signal.throwIfAborted();
    const tree = await system.call<Checkout>("worktree/create", {});
    return {
      path: tree.cwd,
      pending: new PendingCheckout(tree),
      fresh: action === "新建对话",
      name,
    };
  }
  if (action !== "浏览工作树") return;
  const entries = await system.call<Entry[]>("worktree/list", {}, signal);
  if (!entries.length) {
    terminal.notice("此仓库尚无托管工作树");
    return;
  }
  const choices = await Promise.all(
    entries.map(async (entry) => {
      const { owner, checkout, invalidOwner } = entry;
      const session =
        owner && !invalidOwner
          ? await savedSession(settings, owner)
          : undefined;
      const inTree =
        !!session &&
        (session.cwd === checkout.root ||
          session.cwd.startsWith(checkout.root + sep));
      const title = invalidOwner
        ? "无法读取归属"
        : !owner
          ? "未绑定"
          : !inTree
            ? "会话不可用"
            : (session?.name ?? session?.title ?? owner);
      return {
        label:
          title +
          " · " +
          (checkout.branch ?? checkout.headSha.slice(0, 8)) +
          " · " +
          checkout.root,
        session: inTree ? session : undefined,
        entry,
      };
    }),
  );
  const chosen = await terminal.ask(
    "托管工作树",
    choices.map((c) => c.label),
    signal,
  );
  const selected = choices.find((c) => c.label === chosen);
  if (!selected) return;
  const {
    session,
    entry: { checkout, owner, invalidOwner },
  } = selected;
  const active =
    settings.root === checkout.root ||
    settings.root.startsWith(checkout.root + sep);
  const options = [
    ...(session && session.id !== current.id ? ["恢复所属会话"] : []),
    "复制工作目录",
    ...(!active && !invalidOwner ? ["删除工作树"] : []),
  ];
  const operation = await terminal.ask(checkout.root, options, signal);
  if (!operation || !options.includes(operation)) return;
  if (operation === "恢复所属会话" && session) {
    if ((await realpath(session.cwd)) !== session.cwd)
      throw Error("工作树路径已变化");
    return { path: session.cwd, owner: session.id };
  }
  if (operation === "复制工作目录") {
    copy(terminal, session?.cwd ?? checkout.cwd);
    return;
  }
  if (operation === "删除工作树") {
    const decision = await terminal.ask(
      "删除此工作树？会保留对话记录。\n" + checkout.root,
      ["取消", "确认删除"],
      signal,
    );
    if (decision !== "确认删除") return;
    if (session) await system.call("session/acquire", { path: session.path });
    try {
      await system.call("worktree/remove", { root: checkout.root, owner });
    } finally {
      if (session) await system.call("session/release", { path: session.path });
    }
    terminal.notice("已删除工作树  " + checkout.root);
  }
}
