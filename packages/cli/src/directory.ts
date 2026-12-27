// Port of OpenAI Codex rust-v0.180.0 tui/src/{app,chatwidget}/working_directory.rs.
// Prepare a new host and (when saved) fork before releasing the current one.
import { realpath, stat } from "node:fs/promises";
import { homedir } from "node:os";
import { resolve } from "node:path";
import { Agent, System, background, type Settings } from "@cordiact/agent";
import type { Args } from "./args.ts";
import { pickWorktree, type SwitchCheckout } from "./worktree.ts";
import type { Terminal } from "./terminal.ts";

async function ensureIdle(current: Agent, terminal: Terminal) {
  const { group, options, history } = current.state;
  if (
    !terminal.canChangeDirectory() ||
    !history.path ||
    options.side ||
    options.ephemeral ||
    options.noEnvironment
  )
    throw Error("切换目录需要空闲、可保存的主会话，且没有排队消息");
  const children = group.members.filter((m) => m.status !== "shutdown");
  if (
    children.some(
      (m) => m.run || m.status === "running" || m.status === "pending_init",
    )
  )
    throw Error("请等待子代理完成后再切换目录");
  for (const state of [current.state, ...children.map((m) => m.state)]) {
    const [task] = await background(state);
    if (task)
      throw Error(
        "存在后台终端 #" + task.processId + "，请先结束命令后再切换目录",
      );
  }
}

export async function changeWorktree(
  current: Agent,
  terminal: Terminal,
  args: Args,
  signal: AbortSignal,
  mode?: "new" | "fork",
  name?: string,
) {
  await ensureIdle(current, terminal);
  if (args.init.ignore_user_config) throw Error("忽略用户配置时无法管理工作树");
  const checkout = await pickWorktree(current, terminal, signal, mode, name);
  if (!checkout) return;
  try {
    return await changeDirectory(
      current,
      terminal,
      args,
      checkout.path,
      signal,
      checkout,
    );
  } finally {
    checkout.pending?.recovery(terminal);
  }
}

export async function changeDirectory(
  current: Agent,
  terminal: Terminal,
  args: Args,
  path: string,
  signal: AbortSignal,
  checkout?: SwitchCheckout,
) {
  const { history, settings: source, options } = current.state;
  const expanded =
    !path || path === "~"
      ? homedir()
      : path.startsWith("~/")
        ? homedir() + path.slice(1)
        : path;
  const target = await realpath(resolve(source.root, expanded));
  if (!(await stat(target)).isDirectory()) throw Error("目标路径不是目录");
  if (target === source.root && !checkout?.owner) {
    terminal.notice("已在此目录  " + target);
    return;
  }
  if (
    !checkout &&
    (target === source.home || target.startsWith(source.home + "/"))
  )
    throw Error("不能将私有数据目录设为工作目录");
  await ensureIdle(current, terminal);
  const saved =
    !checkout?.fresh &&
    !checkout?.owner &&
    (history.persisted ||
      history.items.length > 0 ||
      history.savedTurns.length > 0);
  const profile = source.permissions?.active?.id;
  if (saved && !checkout && profile && !profile.startsWith(":"))
    throw Error("使用命名权限档案的已保存会话不支持切换目录");
  const system = new System(process.env.CORDIACT_SYSTEM!, target, source.home);
  let adopted = false;
  try {
    const settings = await system.call<Settings>(
      "initialize",
      {
        ...args.init,
        // A relative --add-dir must never be reinterpreted from the new cwd.
        add_dir: args.init.add_dir?.map((dir) => resolve(args.root, dir)),
        sandbox: profile ? undefined : source.sandbox,
        permission_profile: profile,
        approval: source.approval,
        reviewer: source.reviewer,
        provider: source.provider,
      },
      signal,
    );
    if (
      settings.root !== target ||
      settings.sandbox !== source.sandbox ||
      settings.permissions?.active?.id !== profile ||
      settings.approval !== source.approval ||
      settings.reviewer !== source.reviewer ||
      settings.provider !== source.provider ||
      settings.permissions?.network_access !==
        source.permissions?.network_access ||
      settings.permissions?.exclude_slash_tmp !==
        source.permissions?.exclude_slash_tmp ||
      settings.permissions?.exclude_tmpdir_env_var !==
        source.permissions?.exclude_tmpdir_env_var ||
      ((saved || checkout) && settings.history === "none") ||
      (checkout &&
        (settings.untrusted ||
          (saved && settings.instructions !== source.instructions)))
    )
      throw Error("无法保留当前权限和会话设置，已取消切换");
    if (!settings.trusted) {
      const answer = await terminal.ask(
        [
          "目标目录未受信任  " + target,
          "当前权限  " +
            (profile ?? settings.sandbox) +
            " · " +
            settings.approval,
          "项目指令和技能保持禁用。输入 yes 切换，直接回车取消",
        ].join("\n"),
        [],
        signal,
      );
      if (answer?.trim() !== "yes") {
        terminal.notice("已留在原目录");
        return;
      }
    }
    await ensureIdle(current, terminal);
    signal.throwIfAborted();
    if (saved) await history.flush();
    const agent = await Agent.open({
      system,
      settings,
      options: { ...options },
      interaction: terminal,
      plugins: args.v.plugin,
      resume: checkout?.owner
        ? { id: checkout.owner, fork: false }
        : saved
          ? { id: current.id, fork: true, crossRoot: true }
          : undefined,
      seed: checkout?.name
        ? (copy) => copy.name(checkout.name!)
        : saved
          ? (copy) => copy.flush()
          : undefined,
    });
    try {
      await checkout?.pending?.bind(agent);
    } catch (e) {
      await agent.close();
      throw e;
    }
    adopted = true;
    return { agent, system, settings };
  } finally {
    if (!adopted) await system.close();
  }
}
