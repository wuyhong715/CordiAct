// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/exec/src/cli.rs
// and codex-rs/cli/src/main.rs (Apache-2.0).
import { parseArgs } from "node:util";
import { resolve } from "node:path";
import type { Approval, Sandbox, Resume } from "@cordiact/agent";

export const help = `CordiAct · Codex 的 Rust + TypeScript 移植版

  cordiact [选项] [提示词]                 进入编程对话
  cordiact exec [选项] [提示词或 -]       非交互执行，可通过 stdin 输入
  cordiact [exec] resume [ID|--last] [提示词]    交互时可直接选择会话
  cordiact [exec] fork [ID|--last] [提示词]
  cordiact [exec] review [--uncommitted | --base 分支 | --commit SHA]
  cordiact login [status | --device-auth | --with-api-key]
  cordiact logout
  cordiact sandbox [-P 权限档案] -- 程序 [参数...]
  cordiact app-server [--listen stdio://]   编辑器协议 v2
  cordiact mcp list | get 名称 | remove 名称
  cordiact mcp add 名称 [--env 键=值] -- 程序 [参数...]
  cordiact mcp add 名称 --url 地址 [--bearer-token-env-var 环境变量]
  cordiact archive ID|--last
  cordiact unarchive ID|--last
  cordiact sessions [--archived] [--json]
  cordiact models | skills | plugins | doctor
  cordiact features list | enable 名称 | disable 名称

  -C, --cd 目录                工作目录
      --add-dir 目录          附加工作区目录，可重复，写入范围仍由沙盒决定
  -m, --model 名称             指定模型
      --provider 名称          config.toml 中的 model_provider
      --effort 等级            模型思考强度
  -s, --sandbox 档位           read-only / workspace-write / danger-full-access
      --approve-for-me         由独立只读模型审核请求，启用工作区写入
  -a, --ask-for-approval 策略  untrusted / on-request / on-failure / never
  -c, --config 键=值           临时覆盖配置，可重复
  -p, --profile 名称           使用配置档案
  -P, --permission-profile 名称  使用内置或命名权限档案
  -i, --image 文件             附加图片，可重复
      --plugin 绝对路径        显式加载受信任的 TS 或 JS 插件
      --search                 启用实时网页搜索（直连工具模型）
      --no-alt-screen          使用行式终端，保留原终端滚动记录
      --ephemeral              不在磁盘保存会话
      --no-subagents           禁用子代理
      --max-steps 次数          限制模型采样次数
      --skip-git-repo-check    允许在 Git 工作区外执行
      --json                   向 stdout 写入逐行 JSON 事件
      --output-schema 文件     最终回复的 JSON Schema
  -o, --output-last-message 路径  将最后一条回复写入文件
  -V, --version                查看移植版和上游版本
  -h, --help                   查看帮助

默认数据目录为 ~/.cordiact/codex，可通过 CORDIACT_HOME 单独指定。`;

export function parse(argv: string[]) {
  const bool = { type: "boolean" } as const;
  const str = { type: "string" } as const;
  const { values: v, positionals: words } = parseArgs({
    args: argv,
    allowPositionals: true,
    strict: true,
    options: {
      help: { ...bool, short: "h" },
      version: { ...bool, short: "V" },
      model: { ...str, short: "m" },
      config: { ...str, short: "c", multiple: true },
      profile: { ...str, short: "p" },
      "permission-profile": { ...str, short: "P" },
      "permissions-profile": str,
      cd: { ...str, short: "C" },
      "add-dir": { ...str, multiple: true },
      effort: str,
      provider: str,
      sandbox: { ...str, short: "s" },
      "ask-for-approval": { ...str, short: "a" },
      image: { ...str, short: "i", multiple: true },
      plugin: { ...str, multiple: true },
      "dangerously-bypass-approvals-and-sandbox": bool,
      "full-auto": bool,
      "approve-for-me": bool,
      "not-so-yolo": bool,
      "no-subagents": bool,
      "output-last-message": { ...str, short: "o" },
      "output-schema": str,
      "max-steps": str,
      "service-tier": str,
      "skip-git-repo-check": bool,
      json: bool,
      ephemeral: bool,
      search: bool,
      color: str,
      "no-alt-screen": bool,
      archived: bool,
      "with-api-key": bool,
      "device-auth": bool,
      last: bool,
      uncommitted: bool,
      base: str,
      commit: str,
      title: str,
      env: { ...str, multiple: true },
      url: str,
      listen: str,
      "bearer-token-env-var": str,
      enable: { ...str, multiple: true },
      disable: { ...str, multiple: true },
    },
  });
  const exec = words[0] === "exec" || words[0] === "e";
  if (exec) words.shift();
  const reserved = [
    "resume",
    "fork",
    "review",
    ...(exec
      ? []
      : [
          "login",
          "mcp",
          "app-server",
          "sandbox",
          "logout",
          "models",
          "features",
          "sessions",
          "archive",
          "unarchive",
          "skills",
          "plugins",
          "doctor",
          "help",
        ]),
  ];
  const command = reserved.includes(words[0] ?? "") ? words.shift()! : "chat";
  const interactive =
    !exec &&
    command !== "review" &&
    !!process.stdin.isTTY &&
    !!process.stdout.isTTY &&
    !v.json;
  let resume: Resume | undefined;
  if (command === "fork" || command === "resume") {
    const id = v.last ? "last" : words.shift();
    if (!id && !interactive) throw Error(command + " 需要会话 ID 或 --last");
    if (id) resume = { id, fork: command === "fork" };
  }
  if (command === "review" && v["output-schema"])
    throw Error("review 不支持 --output-schema");
  if (command === "review" && v.title != null && !v.commit)
    throw Error("--title 需要配合 --commit 使用");
  const loginStatus = command === "login" && words[0] === "status";
  if (loginStatus) words.shift();
  const bypass = v["dangerously-bypass-approvals-and-sandbox"];
  const auto = v["approve-for-me"] || v["not-so-yolo"];
  if (
    auto &&
    (bypass ||
      v.sandbox ||
      v["ask-for-approval"] ||
      v["full-auto"] ||
      v["permission-profile"] ||
      v["permissions-profile"] ||
      command === "review")
  )
    throw Error("自动审批预设不能与其他权限选项或 review 一起使用");
  if (bypass && (v.sandbox || v["ask-for-approval"] || v["full-auto"]))
    throw Error("互斥的权限选项");
  if ([v.uncommitted, v.base, v.commit].filter(Boolean).length > 1)
    throw Error("只可选择一个审查目标");
  if ([v.uncommitted, v.base, v.commit].some(Boolean) && words.length)
    throw Error("审查目标与自定义提示词不能同时指定");
  if (v["with-api-key"] && v["device-auth"])
    throw Error("只可选择一种登录方式");
  if (v.color && !["auto", "never", "always"].includes(v.color))
    throw Error("color 应为 auto、never 或 always");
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
    throw Error("max-steps 需要正整数");
  const overrides = v.config ?? [];
  for (const key of ["enable", "disable"] as const)
    for (const flag of v[key] ?? []) {
      if (!/^[a-z][a-z0-9_]*$/.test(flag)) throw Error("无效功能名");
      overrides.push("features." + flag + "=" + (key === "enable"));
    }
  const positional = words.join(" ");
  const init = {
    overrides,
    add_dir: v["add-dir"],
    profile: v.profile,
    permission_profile: v["permission-profile"] ?? v["permissions-profile"],
    sandbox,
    approval,
    reviewer: auto ? "auto_review" : undefined,
    provider: v.provider,
    interactive,
  };
  return {
    v,
    init,
    exec,
    interactive,
    command,
    resume,
    positional,
    words,
    loginStatus,
    maxSteps,
    root: resolve(v.cd ?? "."),
  };
}
export type Args = ReturnType<typeof parse>;
