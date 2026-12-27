// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/cli/src/mcp_cmd.rs (Apache-2.0).
import type { Settings, System } from "@cordiact/agent";
import type { Args } from "./args.ts";
import { safe } from "./sanitize.ts";
import { authorize, authorizeAdded, discover } from "./mcp-login.ts";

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
    if (v.json) {
      const output = await system.call<unknown[]>(
        "mcp/describe",
        { name },
        signal,
      );
      print(name ? output[0] : output);
    } else if (!matches.length) print("尚未配置 MCP 服务");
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
  const registration = v["oauth-client-registration"];
  if (registration != null && !["auto", "dcr", "cimd"].includes(registration))
    throw Error("--oauth-client-registration 请选择 auto、cimd 或 dcr");
  if (action === "login" || action === "logout") {
    if (command !== undefined) throw Error("仅接受 MCP 服务名称");
    const server = rows.find((r) => r.name === name);
    if (!server?.enabled || server.transport !== "streamable_http")
      throw Error("OAuth 仅用于已启用的 HTTP MCP 服务");
    if (action === "logout") {
      const result = await system.call<{ removed: boolean }>(
        "mcp/logout",
        { server: name },
        signal,
      );
      return print(
        v.json
          ? result
          : (result.removed ? "已清除 MCP 凭据 " : "未找到 MCP 凭据 ") + name,
      );
    }
    const scopes = v.scopes
      ?.split(",")
      .map((s) => s.trim())
      .filter(Boolean);
    await authorize(args, system, name, signal, scopes);
    return print(
      v.json
        ? { name, success: true }
        : "Successfully logged in to MCP server '" + name + "'.",
    );
  }
  let entry: unknown;
  let discovery: Awaited<ReturnType<typeof discover>> | undefined;
  if (action === "add") {
    const id = v["oauth-client-id"],
      secret = v["oauth-client-secret"],
      resource = v["oauth-resource"];
    if (secret != null && (!secret.trim() || !id?.trim()))
      throw Error("--oauth-client-secret 需要非空 --oauth-client-id 和密钥");
    const oauth = [id, secret, resource, registration].some((x) => x != null);
    if (oauth && (!v.url || v["bearer-token-env-var"]))
      throw Error("OAuth 需要 --url，不能与 Bearer 配置同时使用");
    if (v.url) {
      if (command || v.env?.length) throw Error("--url 与 stdio 参数互斥");
      const token = v["bearer-token-env-var"];
      if (token !== undefined && !/^[A-Za-z_][\w]*$/.test(token))
        throw Error("需要环境变量名");
      if (!token) discovery = await discover(system, v.url, !!id, signal);
      entry = {
        url: v.url,
        bearer_token_env_var: token,
        oauth_resource: resource,
        oauth: id
          ? {
              client_id: id,
              client_secret: secret,
              callback_url: discovery?.callback ?? undefined,
            }
          : undefined,
      };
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
    throw Error(
      "用法  cordiact mcp list | get | add | remove | login | logout",
    );
  await system.call("config/mcp", { name, entry }, signal);
  print(
    v.json
      ? { name, action }
      : (action === "add" ? "已添加 MCP 服务 " : "已移除 MCP 服务 ") + name,
  );
  if (discovery?.supported)
    await authorizeAdded(args, name, signal, discovery.scopes ?? undefined);
}
