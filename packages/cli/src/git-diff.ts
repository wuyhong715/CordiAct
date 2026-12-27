// Port of OpenAI Codex rust-v0.180.0, codex-rs/tui/src/get_git_diff.rs
// (Apache-2.0). Git runs under the active profile, never in the TS process.
import type { Agent } from "@cordiact/agent";
type System = Agent["state"]["system"];
type Event = { type: "ready" } | { type: "stdout" | "stderr"; data: string };
const maxBytes = 4 * 1024 * 1024;
const base = [
  "/usr/bin/git",
  "--no-pager",
  "-c",
  "safe.bareRepository=explicit",
  "-c",
  "core.fsmonitor=false",
  "-c",
  "core.hooksPath=/dev/null",
  "-c",
  "core.quotePath=false",
  "-c",
  "color.ui=false",
];
const compare = [
  "diff",
  "--no-textconv",
  "--no-ext-diff",
  "--submodule=short",
  "--ignore-submodules=dirty",
  "--no-color",
];
const driverNames = /^filter\..*\.(?:process|clean)$/i;

// Do not let repository-defined filters, Git hooks, or lazy fetches run as a
// side effect of reading a diff. No shell or pathname interpolation.
export async function gitDiff(
  system: System,
  signal: AbortSignal,
): Promise<string | null> {
  const env: Record<string, string> = {
    GIT_NO_LAZY_FETCH: "1",
    GIT_ALLOW_PROTOCOL: "",
    GIT_OPTIONAL_LOCKS: "0",
    LC_ALL: "C",
  };
  const prefix = [...base];
  const capture = async (args: string[], budget = maxBytes) => {
    const out: Buffer[] = [];
    const err: Buffer[] = [];
    let remaining = budget;
    let truncated = false;
    const timeout = AbortSignal.timeout(30000);
    const cancel = new AbortController();
    let code = 0;
    try {
      const result = await system.call<{ exitCode: number }, Event>(
        "process/stream",
        { argv: [...prefix, ...args], env },
        AbortSignal.any([signal, timeout, cancel.signal]),
        (frame) => {
          if (frame.type === "ready") return;
          const chunk = Buffer.from(frame.data, "base64");
          (frame.type === "stdout" ? out : err).push(
            chunk.subarray(0, remaining),
          );
          remaining -= Math.min(remaining, chunk.length);
          if (!remaining) {
            truncated = true;
            cancel.abort();
          }
        },
      );
      code = result.exitCode;
    } catch (error) {
      signal.throwIfAborted();
      if (timeout.aborted) throw Error("读取 Git 差异超时");
      if (!truncated) throw error;
    }
    return {
      code,
      truncated,
      out: Buffer.concat(out),
      error: Buffer.concat(err).toString().trim(),
    };
  };
  const probe = await capture([
    "rev-parse",
    "--is-inside-work-tree",
    "--show-cdup",
    "--absolute-git-dir",
  ]);
  if (
    probe.code === 128 &&
    probe.error.startsWith("fatal: not a git repository")
  )
    return null;
  if (probe.code || probe.truncated)
    throw Error(probe.error || "无法读取 Git 工作区");
  const decode = (b: Buffer) =>
    new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(b);
  const root = /^true\n([^\n]*)\n([\s\S]+)\n$/.exec(decode(probe.out));
  if (!root) return null;
  if (root[1])
    prefix.push("-C", root[1], "--git-dir=" + root[2], "--work-tree=.");
  const filters = await capture([
    "config",
    "--null",
    "--name-only",
    "--get-regexp",
    "^filter\\..*\\.(clean|process)$",
  ]);
  if (filters.truncated || ![0, 1].includes(filters.code))
    throw Error("无法确认 Git 过滤器配置");
  const drivers = new Set<string>();
  for (const name of decode(filters.out).split("\0").filter(Boolean)) {
    if (!driverNames.test(name)) throw Error("不支持的 Git 过滤器名称");
    drivers.add(name.slice(0, name.lastIndexOf(".")));
  }
  let count = 0;
  for (const key of drivers)
    for (const suffix of ["clean", "process", "required"]) {
      env["GIT_CONFIG_KEY_" + count] = key + "." + suffix;
      env["GIT_CONFIG_VALUE_" + count++] = suffix === "required" ? "false" : "";
    }
  env.GIT_CONFIG_COUNT = String(count);
  const warnings: string[] = [];
  const staged = await capture([...compare, "--cached"]);
  if (staged.code) warnings.push("暂存区的部分内容无法读取");
  const unstaged = await capture(compare);
  if (unstaged.code) throw Error(unstaged.error || "无法读取未暂存改动");
  let working = unstaged.out.toString();
  let remaining = maxBytes - unstaged.out.length;
  let limited = staged.truncated || unstaged.truncated;
  const files = await capture([
    "ls-files",
    "--others",
    "--exclude-standard",
    "-z",
  ]);
  if (files.code) throw Error(files.error || "无法列出未跟踪文件");
  limited ||= files.truncated;
  let start = 0;
  let total = 0;
  // NUL-delimited raw bytes keep embedded newlines and quotes unambiguous.
  for (let i = files.out.indexOf(0); i >= 0; i = files.out.indexOf(0, start)) {
    const raw = files.out.subarray(start, i);
    start = i + 1;
    if (!raw.length || raw.at(-1) === 47) continue;
    if (++total > 256 || remaining <= 0) {
      limited = true;
      break;
    }
    let file;
    try {
      file = decode(raw);
    } catch {
      warnings.push("已略过非 UTF-8 文件名");
      continue;
    }
    const diff = await capture(
      [...compare, "--no-index", "--", "/dev/null", file],
      remaining,
    );
    if (diff.code > 1 || (!diff.out.length && diff.error))
      warnings.push("无法比较 " + JSON.stringify(file));
    limited ||= diff.truncated;
    remaining -= diff.out.length;
    working += diff.out.toString();
  }
  if (limited) warnings.unshift("差异较大，仅显示部分内容");
  const sections = [...warnings];
  if (staged.out.length) sections.push("已暂存\n" + staged.out.toString());
  if (working)
    sections.push((staged.out.length ? "未暂存与未跟踪\n" : "") + working);
  return sections.join("\n").replace(/\n$/, "");
}
