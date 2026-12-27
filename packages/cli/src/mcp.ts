// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/cli/src/mcp_cmd.rs (Apache-2.0).
import type { Settings, System } from "@cordiact/agent";
import type { Args } from "./args.ts";
import { safe } from "./terminal.ts";

export async function mcp(
  args: Args,
  c: Settings,
  system: System,
  signal: AbortSignal,
  print: (v: unknown) => unknown,
) {
  const { v, words } = args;
  const [action = "list", name, command, ...argv] = words;
  const rows = c.mcp_servers ?? [];
  if (action === "list" || action === "get") {
    if (action === "get" ? !name || command !== undefined : name !== undefined)
      throw Error("用法  cordiact mcp list | get 名称");
    const matches = rows.filter((r) => !name || r.name === name);
    if (name && matches.length === 0) throw Error("未找到 MCP 服务 " + name);
    if (v.json) print(name ? matches[0] : matches);
    else if (!matches.length) print("尚未配置 MCP 服务");
    else
      for (const row of matches)
        print(
          safe(
            [
              row.name.padEnd(22),
              row.transport.padEnd(18),
              row.enabled ? "已启用" : "已禁用",
              row.approval ?? "auto",
            ].join("  "),
          ),
        );
    return;
  }
  if (!name || !/^[\w-]{1,64}$/.test(name))
    throw Error("需要有效的 MCP 服务名称");
  let entry: unknown;
  if (action === "add") {
    if (v.url) {
      if (command || v.env?.length) throw Error("--url 与 stdio 参数互斥");
      const token = v["bearer-token-env-var"];
      if (token !== undefined && !/^[A-Za-z_][\w]*$/.test(token))
        throw Error("需要环境变量名");
      entry = { url: v.url, bearer_token_env_var: token };
    } else {
      if (!command || v["bearer-token-env-var"])
        throw Error("请指定 --url 或 -- 程序 [参数...]");
      const env = Object.fromEntries(
        (v.env ?? []).map((pair) => {
          const index = pair.indexOf("=");
          if (index < 1 || !/^[A-Za-z_]\w*$/.test(pair.slice(0, index)))
            throw Error("--env 需要 键=值");
          return [pair.slice(0, index), pair.slice(index + 1)];
        }),
      );
      entry = {
        command,
        args: argv,
        ...(Object.keys(env).length ? { env } : {}),
      };
    }
  } else if (action !== "remove" || command !== undefined)
    throw Error("用法  cordiact mcp list | get | add | remove");
  await system.call("config/mcp", { name, entry }, signal);
  print(
    v.json
      ? { name, action }
      : (action === "add" ? "已添加 MCP 服务 " : "已移除 MCP 服务 ") + name,
  );
}
