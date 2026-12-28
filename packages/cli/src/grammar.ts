// Command scopes and long/short forms extracted from OpenAI Codex
// rust-v0.181.0-alpha.32 by scripts/cli_contract.py (Apache-2.0).
import release from "../../../upstream/codex/cli.json" with { type: "json" };

interface Scope {
  children: string[];
  options: Record<string, string>;
  help: string;
  short: string;
}
export const scopes: Record<string, Scope> = release.commands;
const extensions = ["sessions", "models", "skills", "plugins"];
const extraSwitches = { "full-auto": true, archived: true };
const extraValues = {
  provider: true,
  "max-steps": true,
  "probe-filesystem-path": true,
};
const extraMany = { plugin: true };
const aliases: Record<string, string> = {
  yolo: "dangerously-bypass-approvals-and-sandbox",
  "not-so-yolo": "approve-for-me",
  "experimental-json": "json",
  "permissions-profile": "permission-profile",
};
type Flags = Partial<
  Record<keyof typeof release.switches | keyof typeof extraSwitches, true> &
    Record<keyof typeof release.values | keyof typeof extraValues, string> &
    Record<keyof typeof release.many | keyof typeof extraMany, string[]>
>;
const switches = { ...release.switches, ...extraSwitches };
const values = { ...release.values, ...extraValues };
const many = { ...release.many, ...extraMany };
const pairs = new Map(
  [
    ["subagents", "no-subagents"],
    ["read-memories", "no-read-memories"],
  ].flatMap(
    ([a, b]) =>
      [
        [a!, b!],
        [b!, a!],
      ] as const,
  ),
);

export class UsageError extends Error {
  constructor(
    message: string,
    readonly route = "",
  ) {
    super(
      message +
        "\n\n用法请见  cordiact " +
        (route ? route + " " : "") +
        "--help",
    );
  }
}

const shared = new Set([
  "config",
  "enable",
  "disable",
  "help",
  "version",
  "json",
]);
const legacy = new Set([
  "provider",
  "plugin",
  "max-steps",
  "full-auto",
  "permission-profile",
]);
const conversations = new Set([
  "",
  "resume",
  "fork",
  "review",
  "exec",
  "exec resume",
  "exec fork",
  "exec review",
  "agents",
]);
function allowed(route: string, key: string) {
  if (shared.has(key) || Object.hasOwn(scopes[route]?.options ?? {}, key))
    return true;
  if (conversations.has(route)) {
    if (legacy.has(key) || Object.hasOwn(scopes[""]!.options, key)) return true;
    // Preserve CordiAct's existing spelling and global flags on either
    // side of resume/fork, and the headless form of top-level review.
    if (route.startsWith("exec") || route === "review")
      return Object.hasOwn(scopes.exec!.options, key);
    return [
      "effort",
      "no-subagents",
      "ephemeral",
      "output-last-message",
      "skip-git-repo-check",
      "service-tier",
      "color",
    ].includes(key);
  }
  if (route === "sessions") return ["archived", "all", "cd"].includes(key);
  if (route === "sandbox")
    return ["sandbox", "add-dir", "ask-for-approval"].includes(key);
  if (["archive", "unarchive", "delete"].includes(route)) return key === "last";
  if (
    route.startsWith("app-server") ||
    route === "doctor" ||
    extensions.includes(route)
  )
    return (
      legacy.has(key) ||
      (route === "doctor" && key === "probe-filesystem-path") ||
      [
        "sandbox",
        "approve-for-me",
        "cd",
        "add-dir",
        "model",
        "effort",
        "no-subagents",
        "ephemeral",
        "profile",
        "ask-for-approval",
      ].includes(key)
    );
  return false;
}

export function cliHelp(route: string, short = false) {
  if (!Object.hasOwn(scopes, route)) {
    if (extensions.includes(route))
      return (
        "cordiact " +
        route +
        " [--json]" +
        (route === "sessions" ? " [--archived] [--all]" : "")
      );
    throw new UsageError("找不到命令 " + route);
  }
  const entry = scopes[route]!;
  const upstream = (short ? entry.short : entry.help)
    .replaceAll(/\bcodex(?= |$)/gm, "cordiact")
    .replaceAll("$CODEX_HOME", "$CORDIACT_HOME");
  const title = route ? "CordiAct · " + route : "CordiAct · 编程助手";
  const extra = route
    ? ""
    : "\n\nCordiAct 扩展\n  sessions   查看会话，可使用 --archived 和 --all\n  models     查看模型\n  skills     查看技能\n  plugins    查看已加载的 TypeScript 服务\n  --plugin <PATH>  加载受信任的 TS / JS 插件，可重复\n  --provider <NAME>  选择模型服务\n  --max-steps <N>  限制采样次数\n\n默认数据目录为 ~/.cordiact/codex，可用 CORDIACT_HOME 指定。";
  return (
    title +
    "  ·  Codex 0.181.0-alpha.32 参数参考（移植中）\n\n" +
    upstream +
    extra
  );
}

export function tokens(argv: string[]) {
  const v: Flags = Object.create(null);
  const flags: Record<string, string | string[] | true> = v;
  const path: string[] = [];
  const positional: string[] = [];
  const rolloutThreads: string[] = [];
  let route = "";
  let short = false,
    help = false,
    literal = false;
  const seen = new Map<string, string>();
  const fail = (message: string): never => {
    throw new UsageError(message, route);
  };
  for (let i = 0; i < argv.length; i++) {
    const raw = argv[i]!;
    const scope = scopes[route];
    if (!literal && raw === "--") {
      literal = true;
      continue;
    }
    if (!literal && raw.startsWith("-") && raw !== "-") {
      const long = raw.startsWith("--");
      let remaining = raw.slice(long ? 2 : 1);
      do {
        const eq = remaining.indexOf("=");
        const key = long ? remaining.split("=", 1)[0]! : remaining[0]!;
        const name = long
          ? Object.hasOwn(aliases, key)
            ? aliases[key]!
            : key
          : (Object.entries(scope?.options ?? {}).find(
              ([, letter]) => letter === key,
            )?.[0] ??
            Object.entries(scopes[""]!.options).find(
              ([, letter]) => letter === key,
            )?.[0] ??
            (key === "P"
              ? "permission-profile"
              : key === "o"
                ? "output-last-message"
                : undefined));
        const label = (long ? "--" : "-") + key;
        if (!name || !allowed(route, name))
          throw new UsageError("无法识别的参数 " + label, route);
        if (name === "help") {
          short = !long;
          help = true;
          break;
        }
        const paired = pairs.get(name);
        const filterThread = route === "migrate-rollouts" && name === "thread";
        const repeat = filterThread || Object.hasOwn(many, name);
        if (!repeat && !paired && seen.get(name) === route)
          fail("参数不可重复使用 " + label);
        seen.set(name, route);
        if (paired) delete flags[paired];
        remaining = long ? "" : remaining.slice(1);
        if (Object.hasOwn(switches, name)) {
          if (long && eq !== -1) fail("开关不接受值 " + label);
          flags[name] = true;
          if (name === "version") break;
          continue;
        }
        if (!repeat && !Object.hasOwn(values, name)) fail("无效参数 " + label);
        let value: string;
        if (long && eq !== -1) value = raw.slice(eq + 3);
        else if (remaining) value = remaining.replace(/^=/, "");
        else {
          if (argv[i + 1] == null || /^-./.test(argv[i + 1]!))
            fail("缺少参数值 " + label);
          value = argv[++i]!;
        }
        if (filterThread) rolloutThreads.push(value);
        else if (repeat) {
          const target = (flags[name] ??= []) as string[];
          target.push(...(name === "image" ? value.split(",") : [value]));
          if (
            name === "image" &&
            route !== "exec resume" &&
            route !== "exec fork" &&
            !(long && eq !== -1)
          ) {
            while (i + 1 < argv.length && !argv[i + 1]!.startsWith("-"))
              target.push(...argv[++i]!.split(","));
          }
        } else flags[name] = value;
        remaining = "";
      } while (remaining);
      if (help || v.version) break;
      continue;
    }
    if (!literal && !positional.length) {
      if (raw === "help" && scope?.children.length) {
        help = true;
        continue;
      }
      const child = !route && raw === "e" ? "exec" : raw;
      if (
        scope?.children.includes(child) ||
        (!route && extensions.includes(child))
      ) {
        path.push(child);
        route = path.join(" ");
        continue;
      }
      if (help) fail("找不到命令 " + raw);
      if (
        [
          "features",
          "mcp",
          "debug",
          "debug app-server",
          "plugin",
          "plugin marketplace",
          "app-server",
          "app-server daemon",
          "login",
          "remote-control",
          "exec-server",
        ].includes(route)
      )
        fail("无法识别的子命令 " + raw);
    }
    positional.push(raw);
    if (route === "sandbox") literal = true;
  }
  if (
    !help &&
    !v.version &&
    [
      "features",
      "mcp",
      "debug",
      "debug app-server",
      "plugin",
      "plugin marketplace",
      "app-server daemon",
    ].includes(route)
  )
    fail("请指定子命令");
  const exec = path[0] === "exec";
  const command = exec ? (path[1] ?? "chat") : (path[0] ?? "chat");
  const words = exec ? positional : [...path.slice(1), ...positional];
  if (help) v.help = true;
  return { v, route, short, exec, command, words, positional, rolloutThreads };
}
