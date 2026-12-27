// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/exec/src/lib.rs,
// cli/src/main.rs and tui/src/app.rs (Apache-2.0).
import { constants } from "node:fs";
import { lstat, open, readFile, realpath, stat } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import {
  Agent,
  appHome,
  assets,
  ensureModels,
  catalogModels,
  errorText,
  listSessions,
  findSession,
  object,
  System,
  moveSession,
  type Resume,
  type SessionOptions,
  type Settings,
} from "@cordiact/agent";
import { completion, modelCatalog } from "./release.ts";
import { reviewArgs, slashReview } from "./review.ts";
import { remote } from "./remote.ts";
import { workspace } from "./remote-workspace.ts";
import { daemon } from "./server/daemon.ts";
import { localSocket } from "./server/wire.ts";
import {
  launchDirectory,
  resumeSelection,
  type PendingCheckout,
} from "./worktree.ts";
import { changeDirectory, changeWorktree } from "./directory.ts";
import { migrations } from "./migrate.ts";
import { sandbox } from "./command.ts";
import { exportBindings } from "./server/exports.ts";
import { sendMessage } from "./server/debug.ts";
import { serve } from "./server/index.ts";
import { mcp } from "./mcp.ts";
import { plugin } from "./plugin.ts";
import { features } from "./features.ts";
import { parse, type Args } from "./args.ts";
import { savedCommand } from "./saved.ts";
import { executor } from "./executor.ts";
import { cliHelp, UsageError } from "./grammar.ts";
import { readPrompt, stdin } from "./prompt-input.ts";
import { Terminal, safe, sideCommand } from "./terminal.ts";
import { Screen, canUseScreen } from "./tui/screen.ts";

const print = (value: unknown) =>
  process.stdout.write(
    (typeof value === "string" ? value : JSON.stringify(value)) + "\n",
  );
async function login(
  system: System,
  args: Args,
  terminal: Terminal,
  signal: AbortSignal,
) {
  if (args.command === "logout") {
    const { removed } = await system.call<{ removed: boolean }>(
      "logout",
      {},
      signal,
    );
    print(
      args.v.json
        ? { removed }
        : removed
          ? "已退出登录"
          : "没有保存在此目录的登录信息",
    );
    return;
  }
  if (args.loginStatus) {
    const { mode } = await system.call<{ mode: string | null }>(
      "auth/status",
      {},
      signal,
    );
    print(args.v.json ? { mode } : mode ? "已登录 · " + mode : "未登录");
    if (!mode) process.exitCode = 1;
    return;
  }
  const mode = args.v["with-access-token"]
    ? "access_token"
    : args.v["with-api-key"]
      ? "api_key"
      : args.v["device-auth"]
        ? "device"
        : "browser";
  const secret = mode === "api_key" || mode === "access_token";
  if (secret && process.stdin.isTTY) throw Error("请通过标准输入传入登录凭据");
  const key = secret ? (await stdin(8192)).toString("utf8").trim() : undefined;
  await system.call<null, { url: string; code?: string }>(
    "login",
    { mode, key },
    signal,
    (e) => {
      terminal.notice(e.url + (e.code ? "\n设备代码  " + e.code : ""));
    },
  );
  print(args.v.json ? { ok: true } : "登录成功");
}
async function inRepo(root: string) {
  for (let d = root; ; d = dirname(d)) {
    if (await stat(join(d, ".git")).catch(() => null)) return true;
    if (dirname(d) === d) return false;
  }
}
async function lastMessage(path: string, value: string) {
  const file = await open(
    path,
    constants.O_WRONLY |
      constants.O_CREAT |
      constants.O_TRUNC |
      constants.O_NOFOLLOW,
    0o600,
  );
  try {
    await file.writeFile(value);
  } finally {
    await file.close();
  }
}

async function start(
  args: Args,
  system: System,
  terminal: Terminal,
  signal: AbortSignal,
  checkout?: PendingCheckout,
) {
  const { v, command, init } = args;
  if (command === "login" || command === "logout")
    return login(system, args, terminal, signal);
  const earlyProbe = (v as Record<string, unknown>)["probe-filesystem-path"];
  if (command === "doctor" && typeof earlyProbe === "string") {
    try {
      const path = resolve(earlyProbe);
      const info = await lstat(path);
      if (!info.isDirectory()) throw Error("not a directory");
      const file = await open(
        path,
        constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW,
      );
      await file.close();
      if (v.json) print({ ok: true, path });
      process.exitCode = 0;
    } catch (error) {
      if (v.json)
        print({ ok: false, path: earlyProbe, error: safe(errorText(error)) });
      process.exitCode = 1;
    }
    return;
  }
  const originalSystem = system;
  let c = await system.call<Settings>("initialize", init, signal);
  if (args.route === "debug models" || args.command === "models")
    await ensureModels(system, c, signal);
  if (args.command === "models") {
    const rows = catalogModels(c)
      .filter((m) => m.visibility === "list")
      .map((m) => ({
        id: m.slug,
        name: m.display_name,
        effort: m.default_reasoning_level,
        context_window: m.context_window,
        tool_mode: m.tool_mode ?? "direct",
      }));
    if (args.v.json) print(rows);
    else
      for (const m of rows)
        print(m.id.padEnd(24) + m.effort.padEnd(10) + m.context_window);
    return;
  }
  if (args.route === "debug models")
    return void print(c.modelCatalog ?? modelCatalog());
  if (command === "migrate-rollouts" || command === "migrate-nfs-db")
    return migrations(args, system, c, signal);
  if (command === "sandbox") return sandbox(args, system, signal);
  if (command === "mcp") return mcp(args, c, system, signal, print);
  if (command === "plugin")
    return void print(await plugin(args, c, system, signal));
  if (command === "features")
    return features(args, c.features, system, signal, print);
  if (["archive", "unarchive", "queue", "delete"].includes(command)) {
    print(await savedCommand(args, c, system, signal));
    return;
  }
  if (command === "sessions") {
    const sessions = (await listSessions(c, 5000, "", !!v.all, !!v.archived))
      .sort((a, b) => b.updatedAt! - a.updatedAt!)
      .slice(0, 20)
      .map((s) => ({
        id: s.id,
        title: s.name ?? s.title,
        timestamp: s.timestamp,
        model: s.model,
      }));
    if (v.json) print(sessions);
    else
      for (const s of sessions)
        print(
          safe(s.id + "  " + s.timestamp.slice(0, 16) + "  " + (s.title ?? "")),
        );
    return;
  }
  if (command === "doctor") {
    const started = Date.now();
    const endpoint = (c as Settings & { endpoint?: string }).endpoint;
    const test = await system.call<{ exit_code: number; output: string }>(
      "process/exec",
      { argv: ["/usr/bin/printf", "ready"], yield_time_ms: 5000 },
      signal,
    );
    const ready = test.exit_code === 0 && test.output === "ready";

    const checkRows = [
      {
        id: "system",
        category: "runtime",
        status: ready ? "ok" : "fail",
        summary: ready
          ? "Rust system bridge is ready"
          : "Rust system bridge failed",
        details: ready ? {} : { output: safe(test.output) },
        issues: ready ? [] : [{ severity: "fail", cause: safe(test.output) }],
        remediation: ready ? null : "检查 cordiactd、运行时权限和沙盒配置",
        durationMs: Date.now() - started,
      },
      {
        id: "configuration",
        category: "config",
        status: "ok",
        summary: "Configuration loaded",
        details: {},
        issues: [],
        remediation: null,
        durationMs: 0,
      },
      {
        id: "provider",
        category: "network",
        status: v["network-only"] && !endpoint ? "warning" : "ok",
        summary: endpoint
          ? "Provider endpoint is configured"
          : "Provider endpoint is local or deferred",
        details: endpoint ? { endpoint: safe(endpoint) } : {},
        issues:
          v["network-only"] && !endpoint
            ? [
                {
                  severity: "warning",
                  cause: "No remote provider endpoint is configured",
                },
              ]
            : [],
        remediation:
          v["network-only"] && !endpoint
            ? "配置模型服务后重试 --network-only"
            : null,
        durationMs: 0,
      },
    ];
    const checks = Object.fromEntries(checkRows.map((row) => [row.id, row]));
    const overall = checkRows.some((row) => row.status === "fail")
      ? "fail"
      : checkRows.some((row) => row.status === "warning")
        ? "warning"
        : "ok";
    const result = {
      // Keep the historical fields consumed by CordiHost and guest diagnostics.
      cordiact: assets.version,
      codex: assets.codex,
      upstream: assets.commit,
      system: ready,
      agent: "typescript",
      sandbox: c.sandbox,
      permissions: c.permissions,
      provider: c.provider,
      root: c.root,
      home: c.home,
      schemaVersion: 1,
      generatedAt: new Date().toISOString(),
      overallStatus: overall,
      codexVersion: assets.codex,
      checks,
    };
    if (v.json) print(result);
    else {
      for (const row of checkRows) {
        const label = row.status === "ok" ? "OK" : row.status.toUpperCase();
        print(
          (v.ascii ? label : label === "OK" ? "✓" : "⚠") +
            " " +
            row.id +
            "  " +
            row.summary,
        );
        if (v.all || !v.summary)
          for (const detail of Object.values(row.details))
            print("  " + safe(detail));
      }
      print((v.summary || v.ascii ? "" : "\n") + "Overall status  " + overall);
    }
    if (!ready) {
      terminal.notice(test.output);
      process.exitCode = 1;
    }
    return;
  }
  if (v["output-schema"] && args.interactive)
    throw Error("--output-schema 需要非交互模式");
  const metaCommand =
    command === "plugins" ||
    command === "skills" ||
    args.route === "debug prompt-input";
  if (
    !args.interactive &&
    !metaCommand &&
    !v["skip-git-repo-check"] &&
    !c.trusted &&
    !(await inRepo(c.root))
  ) {
    throw Error(
      "当前目录未受信任且不在 Git 仓库内。使用 --skip-git-repo-check 可在此目录执行。",
    );
  }
  const initialPrompt = metaCommand ? "" : await readPrompt(args);
  const options: SessionOptions = {
    launch: {
      source: args.interactive ? "cli" : "exec",
      threadSource: v["thread-source"],
      explicit: [
        ...args.init.overrides.map((s) => s.split("=", 1)[0]!.trim()),
        ...(args.init.reviewer ? ["approvals_reviewer"] : []),
        ...(args.init.sandbox || args.init.permission_profile
          ? ["sandbox_mode"]
          : []),
        ...(args.init.approval ? ["approval_policy"] : []),
      ],
    },
    model: v.model ?? "",
    effort: v.effort,
    interactive: args.interactive,
    ephemeral: metaCommand || !!v.ephemeral,
    search: v.search ? "live" : undefined,
    subagents: !v["no-subagents"] || !!c.agents?.v2_enabled,
    maxSteps: args.maxSteps,
    serviceTier: v["service-tier"] ?? c.service_tier ?? undefined,
    schema: v["output-schema"]
      ? object(JSON.parse(await readFile(v["output-schema"], "utf8")))
      : undefined,
  };
  const create = (
    resume?: Resume,
    initial?: { options: SessionOptions; markdown?: string; name?: string },
    target = system,
    config = c,
  ) =>
    Agent.open({
      system: target,
      settings: { ...config },
      options: { ...(initial?.options ?? options) },
      seed: initial?.name
        ? (history) => history.name(initial.name!)
        : undefined,
      approvedPlan: initial?.markdown,
      interaction: metaCommand
        ? {
            event: () => {},
            delta: () => {},
            notice: () => {},
            approve: async () => false,
            ask: async () => undefined,
          }
        : terminal,
      plugins: v.plugin,
      resume: resume ? resumeSelection(args, resume) : undefined,
    });
  let resume = args.resume;
  if (!resume && (command === "resume" || command === "fork")) {
    const id = await terminal.session(c, command === "fork", signal);
    if (!id) return;
    resume = { id, fork: command === "fork" };
  }
  if (resume && !args.resume && v.all && !v.cd) {
    const entry = await findSession(c, resumeSelection(args, resume));
    if (entry && entry.cwd !== c.root) {
      const selected = new System(
        process.env.CORDIACT_SYSTEM!,
        await realpath(entry.cwd),
        c.home,
      );
      try {
        c = await selected.call<Settings>("initialize", init, signal);
        system = selected;
      } catch (e) {
        await selected.close();
        throw e;
      }
    }
  }
  let current = await create(resume).catch(async (error) => {
    if (system !== originalSystem) await system.close();
    throw error;
  });
  // Permissions, grants and long-lived MCP clients belong to their thread.
  // A failed replacement cannot mutate the current thread's Rust settings.
  async function replace(
    next?: Resume,
    initial?: Parameters<typeof create>[1],
  ) {
    let root = c.root;
    if (next) {
      const entry = await findSession(c, resumeSelection(args, next));
      if (entry) root = await realpath(entry.cwd);
    }
    const host = new System(process.env.CORDIACT_SYSTEM!, root, c.home);
    const previous = current,
      old = system;
    try {
      const settings = await host.call<Settings>(
        "initialize",
        {
          ...init,
          add_dir: init.add_dir?.map((dir) => resolve(args.root, dir)),
        },
        signal,
      );
      current = await create(next, initial, host, settings);
      system = host;
      c = settings;
    } catch (e) {
      await host.close();
      throw e;
    }
    try {
      await previous.close();
    } finally {
      await old.close();
    }
  }
  let side: { owner: Agent; restore: () => void } | undefined;
  async function leaveSide() {
    if (!side) return;
    const child = current;
    const { owner, restore } = side;
    current = owner;
    side = undefined;
    try {
      await child.close();
    } finally {
      restore();
    }
  }
  try {
    await checkout?.bind(current);
    if (args.route === "debug prompt-input") {
      const input = await current.promptInput(
        args.words[1]?.replace(/\r\n?/g, "\n"),
        v.image ?? [],
        signal,
      );
      print(JSON.stringify(input, null, 2));
      return;
    }
    if (metaCommand) {
      const rows =
        command === "plugins"
          ? current.state.plugins.ids()
          : await current.skills();
      if (v.json) print(rows);
      else
        for (const row of rows)
          print(
            safe(typeof row === "string" ? row : row.name + "  " + row.path),
          );
      return;
    }
    let prompt = initialPrompt;
    if (!args.interactive && command === "fork" && !prompt) {
      await current.state.history.flush();
      return;
    }
    if (!args.interactive) {
      const answer =
        command === "review"
          ? await current.review(
              reviewArgs(prompt, v.base, v.commit, v.title),
              signal,
            )
          : await current.run(prompt, v.image ?? [], signal);
      if (!v.json) print(process.stdout.isTTY ? safe(answer) : answer);
      if (v["output-last-message"])
        await lastMessage(v["output-last-message"], answer);
      return;
    }
    terminal.startSession(current);
    let images = v.image ?? [];
    for (;;) {
      let input = prompt || (await terminal.prompt(signal));
      prompt = "";
      if (signal.aborted) break;
      if (input === undefined || ["/exit", "/quit"].includes(input.trim())) {
        if (!side || process.stdin.readableEnded) break;
        await leaveSide();
        continue;
      }
      if (input.trim() === "/back") {
        if (side) await leaveSide();
        else terminal.notice("已在主会话中");
        continue;
      }
      if (!input.trim()) continue;
      const cancel = new AbortController();
      const stop = () => cancel.abort();
      process.on("SIGINT", stop);
      const active = AbortSignal.any([signal, cancel.signal]);
      try {
        const openSide = sideCommand(input);
        if (openSide) {
          const owner = current;
          current = await owner.side(v.plugin);
          side = { owner, restore: terminal.enterSide(owner, current) };
          input = openSide[1] ?? "";
          if (!input) continue;
        }
        if (
          !openSide &&
          side &&
          /^\/(?:archive|rename|new|clear|fork|resume|trust|worktree|cd)(?:\s|$)/.test(
            input.trim(),
          )
        )
          throw Error("请用 /back 返回主会话后再操作");
        if (!openSide && /^\/(?:cd|worktree)(?:\s|$)/.test(input.trim())) {
          const worktree = input.trim().startsWith("/worktree");
          if (worktree && input.trim() !== "/worktree")
            throw Error("/worktree 不接受参数");
          const next = worktree
            ? await changeWorktree(current, terminal, args, active)
            : await changeDirectory(
                current,
                terminal,
                args,
                input.trim().slice(3).trim(),
                active,
              );
          if (next) {
            const prev = current;
            const oldSystem = system;
            current = next.agent;
            system = next.system;
            c = next.settings;
            try {
              await prev.close();
            } finally {
              await oldSystem.close();
              terminal.startSession(current);
              terminal.notice("工作目录已切换  " + c.root);
            }
          }
          continue;
        }
        if (!openSide && input.trim() === "/archive") {
          if (!current.state.history.path) throw Error("临时会话无法归档");
          await current.state.history.flush();
          const prev = current;
          await replace();
          terminal.startSession(current);
          await moveSession(system, c, prev.id, true);
          terminal.notice(
            "已归档  " +
              prev.id +
              " · 恢复可运行 cordiact unarchive " +
              prev.id,
          );
          continue;
        }
        const fresh =
          !openSide && /^\/(new|clear)(?:\s+([\s\S]*))?$/.exec(input.trim());
        if (fresh) {
          const previous = current;
          await replace(undefined, {
            options: previous.state.options,
            name: fresh[2]?.trim(),
          });
          terminal.startSession(current, fresh[1] === "clear");
          continue;
        }
        if (
          !openSide &&
          (input.trim() === "/fork" ||
            input.trim() === "/resume" ||
            input.startsWith("/resume ") ||
            input.startsWith("/fork "))
        ) {
          const fork = input.trim() === "/fork" || input.startsWith("/fork ");
          const id = fork
            ? input.slice(5).trim() || current.id
            : input.trim() === "/resume"
              ? await terminal.session(c, false, active)
              : input.slice(8).trim();
          if (!id) continue;
          if (!fork && id === current.id) {
            terminal.notice("已在此会话中");
            continue;
          }
          const resume = { id, fork };
          await replace(resume);
          terminal.startSession(current);
          continue;
        }
        if (!openSide && input.startsWith("!")) {
          const command = await terminal.confirmUserCommand(
            current,
            input,
            active,
          );
          if (!command) continue;
          terminal.begin(input, stop);
          await current.userCommand(command, active);
          continue;
        }
        const review =
          !openSide && /^\/review(\s|$)/.test(input.trim())
            ? slashReview(input)
            : undefined;
        const request =
          !openSide && !review && input.startsWith("/")
            ? await terminal.command(current, input, active)
            : input;
        if (!request) continue;
        terminal.begin(input, stop);
        const answer = review
          ? await current.review(review, active)
          : await current.run(request, images, active);
        if (!side && v["output-last-message"])
          await lastMessage(v["output-last-message"], answer);
        const plan = await terminal.implementation(current, active);
        if (plan) {
          const next = {
            ...current.state.options,
            planMode: false,
            collaborationInstructions: undefined,
          };
          if (plan.fresh) {
            await replace(undefined, {
              options: next,
              markdown: plan.markdown,
            });
            terminal.startSession(current);
          } else Object.assign(current.state.options, next);
          prompt = assets.prompts["collaboration/implement"]!;
        }
      } catch (e) {
        if (!cancel.signal.aborted) terminal.failure(e);
      } finally {
        terminal.finish();
        process.off("SIGINT", stop);
        images = [];
      }
      if (signal.aborted) break;
    }
    if (!options.ephemeral)
      terminal.notice(
        "继续此会话  cordiact resume " + (side?.owner ?? current).id,
      );
  } finally {
    try {
      await current.close();
    } finally {
      try {
        await side?.owner.close();
      } finally {
        if (system !== originalSystem) await system.close();
      }
    }
  }
}

async function main() {
  const args = parse(process.argv.slice(2));
  if (args.v.help || args.command === "help") {
    print(cliHelp(args.route, args.short));
    return;
  }
  if (args.v.version) {
    print(Agent.version());
    return;
  }
  if (args.command === "completion") {
    process.stdout.write(completion(args.words[0]));
    return;
  }
  if (args.route === "debug models" && args.v.bundled)
    return void print(modelCatalog());
  if (
    args.route === "app-server generate-json-schema" ||
    args.route === "app-server generate-ts"
  )
    return exportBindings(args);
  const binary = process.env.CORDIACT_SYSTEM;
  if (!binary) throw Error("请通过 cordiact 启动程序运行");
  if (!args.v.remote) args.root = await realpath(args.root);
  const controller = new AbortController();
  if (args.command === "exec-server") {
    const stop = () => controller.abort();
    process.on("SIGINT", stop);
    process.on("SIGTERM", stop);
    try {
      await executor(args, binary, controller.signal);
    } finally {
      process.off("SIGINT", stop);
      process.off("SIGTERM", stop);
    }
    return;
  }
  if (
    ![
      "chat",
      "agents",
      "debug",
      "review",
      "resume",
      "fork",
      "app-server",
      "features",
      "login",
      "logout",
      "mcp",
      "archive",
      "queue",
      "delete",
      "unarchive",
      "sandbox",
      "migrate-rollouts",
      "migrate-nfs-db",
      "update",
      "sessions",
      "doctor",
      "models",
      "plugins",
      "plugin",
      "skills",
    ].includes(args.command) ||
    args.route === "sandbox uninstall"
  )
    throw Error("此构建尚未支持该命令 " + args.route);
  if (args.v.cloud || args.v["cyber-access-program"])
    throw Error("此构建尚未支持选中的运行环境或服务，已停止执行");
  const terminal = canUseScreen(args)
    ? new Screen(args, controller.signal)
    : new Terminal(args);
  const cancel = () => controller.abort();
  if (!args.interactive) process.on("SIGINT", cancel);
  process.on("SIGTERM", cancel);
  if (args.route === "debug app-server send-message-v2") {
    try {
      await sendMessage(args, binary, controller.signal);
    } finally {
      process.off("SIGINT", cancel);
      process.off("SIGTERM", cancel);
    }
    return;
  }
  if (args.command === "update") {
    const result = await daemon(args, binary, controller.signal);
    if (result) print(result);
    return;
  }
  if (args.command === "app-server") {
    if (args.route.startsWith("app-server daemon ")) {
      process.on("SIGINT", cancel);
      try {
        const result = await daemon(args, binary, controller.signal);
        if (result) print(result);
      } finally {
        process.off("SIGINT", cancel);
        process.off("SIGTERM", cancel);
      }
      return;
    }
    if (args.v["print-startup-config"]) {
      const sys = new System(binary, args.root, appHome());
      try {
        await sys.call("initialize", args.init, controller.signal);
        print({
          appServerVersion: assets.version,
          configRequirements: {
            supportsIndependentSpeedModes: true,
            requirements: null,
          },
        });
      } finally {
        await sys.close();
      }
      return;
    }
    if (args.interactive) process.on("SIGINT", cancel);
    try {
      await serve(args, binary, controller.signal);
    } finally {
      process.off("SIGINT", cancel);
      process.off("SIGTERM", cancel);
    }
    return;
  }
  let system: System | undefined;
  let checkout: PendingCheckout | undefined;
  try {
    if (
      !args.v.remote &&
      !args.v["no-daemon"] &&
      ["queue", "archive", "unarchive", "delete", "agents"].includes(
        args.command,
      )
    ) {
      const path = localSocket();
      if (await lstat(path).catch(() => undefined))
        args.v.remote = "unix://" + path;
    }
    if (args.command === "agents" || (args.interactive && args.v.remote))
      return await workspace(
        args,
        binary,
        terminal,
        controller.signal,
        lastMessage,
      );
    if (args.v.remote)
      return await remote(
        args,
        terminal,
        controller.signal,
        print,
        lastMessage,
      );
    const home = appHome();
    const target = await launchDirectory(
      args,
      binary,
      home,
      terminal,
      controller.signal,
    );
    if (target === false) return;
    checkout = target;
    system = new System(binary, args.root, home);
    await start(args, system, terminal, controller.signal, checkout);
  } catch (e) {
    if (!terminal.reported) throw e;
    process.exitCode = controller.signal.aborted ? 130 : 1;
  } finally {
    process.off("SIGINT", cancel);
    process.off("SIGTERM", cancel);
    terminal.close();
    checkout?.recovery(terminal);
    await system?.close();
  }
}
main().catch((e) => {
  process.stderr.write("cordiact: " + safe(errorText(e)) + "\n");
  process.exitCode =
    e instanceof UsageError ? 2 : e?.name === "AbortError" ? 130 : 1;
});
