// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/{exec,cli}/src,
// including launch_flags.rs and conversation_options.rs (Apache-2.0).
import { resolve } from "node:path";
import type { Approval, Sandbox, Resume } from "@cordiact/agent";
import { assets } from "@cordiact/agent";
import { tokens, UsageError } from "./grammar.ts";

function validate(input: ReturnType<typeof tokens>) {
  const { v, route, command, words, exec, positional } = input;
  const fail = (reason: string): never => {
    throw new UsageError(reason, route);
  };
  const requireLocal = (key: string) => {
    if (v.remote || v.cloud) throw Error("--" + key + " 仅适用于本地会话");
  };
  const check = (key: keyof typeof v, choices: string[]) => {
    const value = v[key];
    if (typeof value === "string" && !choices.includes(value))
      fail("--" + key + " 请选择 " + choices.join(" / "));
  };
  check("web-search", ["disabled", "cached", "indexed", "live"]);
  check("approvals-reviewer", ["user", "auto-review", "auto_review"]);
  check("reasoning-summary", ["auto", "concise", "detailed", "none"]);
  check("verbosity", ["low", "medium", "high"]);
  check("color", ["auto", "never", "always"]);
  check("ask-for-approval", ["untrusted", "on-request", "on-failure", "never"]);
  check("sandbox", ["read-only", "workspace-write", "danger-full-access"]);
  check("ws-auth", ["capability-token", "signed-bearer-token"]);
  check("remote-transport", ["noise", "direct"]);
  check("linux-sandbox-pid-namespace", ["isolate", "inherit"]);
  if (v.profile != null && !/^[A-Za-z0-9_-]+$/.test(v.profile))
    fail("--profile 需要纯档案名");
  if (v["service-tier"] === "") fail("--service-tier 不能为空");
  if (v["remote-auth-token-env"] && !v.remote)
    throw Error("--remote-auth-token-env 需要 --remote");
  if (v.remote && v.cloud) throw Error("--remote 和 --cloud 互斥");
  if (command !== "mcp" && v.env && (!v.cloud || v.env.length !== 1))
    fail("--env 需要与 --cloud 一起使用并指定一个环境");
  if (v.trust && v["ignore-user-config"])
    throw Error("--trust 与 --ignore-user-config 不能同时使用");
  if (v.worktree) {
    requireLocal("worktree");
    if (
      v.ephemeral ||
      v["ignore-user-config"] ||
      !["chat", "fork"].includes(command)
    )
      throw Error("--worktree 仅适用于可保存的新会话或分支");
  }
  if (route.startsWith("app-server daemon ") && positional.length)
    fail("此命令不接受位置参数");
  if (command === "plugin") {
    if (v.available && !v.json) fail("--available 需要 --json");
    const list = route.endsWith(" list");
    if (
      list
        ? positional.length > 0
        : route === "plugin marketplace upgrade"
          ? positional.length > 1
          : positional.length !== 1
    )
      fail("请检查插件命令的位置参数");
  }
  if (command === "migrate-rollouts") {
    const mib = v["max-mib-per-second"];
    if (
      mib !== undefined &&
      (!/^\+?[0-9]+$/.test(mib) ||
        BigInt(mib) < 1n ||
        BigInt(mib) > 18446744073709551615n)
    )
      fail("--max-mib-per-second 需要正整数");
    for (const id of input.rolloutThreads) {
      const value =
        id.startsWith("{") && id.endsWith("}")
          ? id.slice(1, -1)
          : id.replace(/^urn:uuid:/i, "");
      if (
        !/^(?:[\da-f]{32}|[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12})$/i.test(
          value,
        )
      )
        fail("--thread 需要有效的会话 UUID");
    }
  }
  if (command === "queue") {
    if (v["no-daemon"] && !v.remote)
      throw Error("--no-daemon cannot be used with queue");
    if (!v.thread || !v.message || positional.length)
      fail("需要 --thread 和 --message");
    if (
      v.model ||
      v.image ||
      v.sandbox ||
      v["approve-for-me"] ||
      v["dangerously-bypass-approvals-and-sandbox"] ||
      v.search ||
      v.oss ||
      v["add-dir"] ||
      (v.remote && v.cd) ||
      v.config?.some((s) => /^\s*model\s*=/.test(s))
    )
      fail("queue 使用原会话的设置");
  }
  if (
    command === "completion" &&
    (words.length > 1 ||
      !["bash", "elvish", "fish", "powershell", "zsh"].includes(
        words[0] ?? "bash",
      ))
  )
    fail("请选择 bash、elvish、fish、powershell 或 zsh");
  if (
    command === "login" &&
    [
      v["with-api-key"],
      v["with-access-token"],
      v["device-auth"],
      words[0] === "status",
    ].filter(Boolean).length > 1
  )
    fail("只可选择一种登录方式");
  const bypass = v["dangerously-bypass-approvals-and-sandbox"];
  const permission = v["permission-profile"];
  if (
    v["approve-for-me"] &&
    (bypass ||
      v.sandbox ||
      v["ask-for-approval"] ||
      v["full-auto"] ||
      permission ||
      command === "review")
  )
    fail("自动审批预设不能与其他权限选项或 review 一起使用");
  if (
    bypass &&
    (v.sandbox || permission || v["ask-for-approval"] || v["full-auto"])
  )
    fail("互斥的权限选项");
  if (command === "review" && v["output-schema"])
    throw Error("review 不支持 --output-schema");
  if (v.title != null && v.commit == null)
    fail("--title 需要配合 --commit 使用");
  const targets = [v.uncommitted, v.base, v.commit].filter((x) => x != null);
  if (targets.length > 1) fail("只可选择一个审查目标");
  if (targets.length && words.length)
    fail("审查目标与自定义提示词不能同时指定");
  if (
    (command === "chat" ||
      command === "review" ||
      route === "debug prompt-input") &&
    positional.length > 1
  )
    fail("提示词包含空格时请加引号");
  if (
    ["fork", "resume"].includes(command) &&
    positional.length > (v.last ? 1 : 2)
  )
    fail("会话命令参数过多");
  if (
    ["archive", "unarchive", "delete"].includes(command) &&
    positional.length !== (v.last ? 0 : 1)
  )
    fail("请提供会话 ID 或名称");
  if (
    [
      "logout",
      "login",
      "doctor",
      "models",
      "skills",
      "plugins",
      "sessions",
      "agents",
      "features list",
      "debug models",
      "app-server",
      "app-server proxy",
      "app-server generate-ts",
      "app-server generate-json-schema",
      "update",
      "migrate-rollouts",
      "migrate-nfs-db",
      "exec-server",
      "exec-server forward",
    ].includes(route) &&
    positional.length
  )
    fail("此命令不接受位置参数");
  if (
    ["app-server generate-ts", "app-server generate-json-schema"].includes(
      route,
    ) &&
    !v.out
  )
    fail("请指定 --out 目录");
  if (route === "debug app-server send-message-v2" && positional.length !== 1)
    fail("send-message-v2 需要一条用户消息");
  if (v.stdio && v.listen) fail("--stdio 与 --listen 不能同时使用");
  for (const key of [
    "web-search",
    "approvals-reviewer",
    "reasoning-summary",
    "verbosity",
    "service-tier",
    "read-memories",
    "no-read-memories",
    "subagents",
    "no-subagents",
  ] as const)
    if (v[key] != null) requireLocal(key);
  if (command === "review" && (v["web-search"] || v["approvals-reviewer"]))
    throw Error("--web-search 和 --approvals-reviewer 不适用于 review");
  if (v["approvals-reviewer"] && v["approve-for-me"])
    fail("--approvals-reviewer 与 --approve-for-me 互斥");
  if (exec && command !== "chat" && (v.subagents || v["no-subagents"]))
    throw Error("--subagents 和 --no-subagents 需要新会话");
  if (
    ["resume", "fork"].includes(command) &&
    (v["read-memories"] || v["no-read-memories"])
  )
    throw Error("--read-memories 和 --no-read-memories 需要新会话或 review");
  if (command === "resume" && v["service-tier"])
    throw Error("--service-tier 需要新会话、分支或 review");
  if (
    exec &&
    command === "fork" &&
    words.length === (v.last ? 0 : 1) &&
    (v.verbosity || v["web-search"])
  )
    throw Error("--verbosity 和 --web-search 在分叉时需要提示词");
  if (
    command === "doctor" &&
    [v["network-only"], v.all, v.summary].filter(Boolean).length > 1
  )
    fail("--summary、--all、--network-only 互斥");
}

export function parse(argv: string[]) {
  const parsed = tokens(argv);
  const { v, command, exec, route, short, words } = parsed;
  const interactive =
    !exec &&
    ["chat", "resume", "fork", "agents"].includes(command) &&
    !!process.stdin.isTTY &&
    !!process.stdout.isTTY &&
    !v.json;
  const meta = v.help || v.version;
  if (!meta) validate(parsed);
  let resume: Resume | undefined;
  if (command === "fork" || command === "resume") {
    const id = v.last ? "last" : words.shift();
    if (!id && !meta && !interactive)
      throw new UsageError(command + " 需要会话 ID 或 --last", route);
    if (id) resume = { id, fork: command === "fork" };
  }
  const loginStatus = command === "login" && words[0] === "status";
  if (loginStatus) words.shift();
  const bypass = v["dangerously-bypass-approvals-and-sandbox"];
  const auto = v["approve-for-me"];
  const sandbox: Sandbox | undefined = bypass
    ? "danger-full-access"
    : ((v.sandbox as Sandbox | undefined) ??
      (command === "review"
        ? "read-only"
        : v["full-auto"] || auto
          ? "workspace-write"
          : undefined));
  const approval: Approval | undefined = bypass
    ? "never"
    : auto
      ? "on-request"
      : (v["ask-for-approval"] as Approval | undefined);
  const maxSteps =
    v["max-steps"] === undefined ? undefined : Number(v["max-steps"]);
  if (
    maxSteps !== undefined &&
    (!Number.isSafeInteger(maxSteps) || maxSteps < 1)
  )
    throw new UsageError("max-steps 需要正整数", route);
  const overrides = [...(v.config ?? [])];
  for (const key of ["enable", "disable"] as const)
    for (const flag of v[key] ?? []) {
      const name = Object.hasOwn(assets.featureAliases, flag)
        ? assets.featureAliases[flag]!
        : flag;
      if (
        !assets.features.some((f) => f.name === name) &&
        name !== "plan_tool" &&
        name !== "tool_registry"
      )
        throw Error("Unknown feature flag: " + flag);
      overrides.push("features." + name + "=" + (key === "enable"));
    }
  const preference = v.subagents ? true : v["no-subagents"] ? false : undefined;
  const memory = v["read-memories"]
    ? true
    : v["no-read-memories"]
      ? false
      : undefined;
  for (const [name, value] of [
    ["model_reasoning_summary", v["reasoning-summary"]],
    ["model_reasoning_effort", v.effort],
    ["model_verbosity", v.verbosity],
    ["service_tier", v["service-tier"]],
    ["web_search", v["web-search"] ?? (v.search ? "live" : undefined)],
    ["agents.enabled", preference],
    ["memories.use_memories", memory],
  ] as const)
    if (value != null) overrides.push(name + "=" + JSON.stringify(value));
  const init = {
    overrides,
    add_dir: v["add-dir"],
    profile: v.profile,
    permission_profile: v["permission-profile"],
    sandbox,
    approval,
    reviewer: auto ? "auto_review" : v["approvals-reviewer"]?.replace("-", "_"),
    provider: v.oss ? v["local-provider"] : v.provider,
    interactive,
    oss: v.oss,
    trust: v.trust,
    strict_config: v["strict-config"],
    ignore_user_config: v["ignore-user-config"],
    ignore_rules: v["ignore-rules"],
    bypass_hook_trust: v["dangerously-bypass-hook-trust"],
  };
  return {
    v,
    init,
    route,
    short,
    exec,
    interactive,
    command,
    resume,
    positional: words.join(" "),
    rolloutThreads: parsed.rolloutThreads,
    words,
    loginStatus,
    maxSteps,
    root: resolve(v.cd ?? "."),
  };
}
export type Args = ReturnType<typeof parse>;
