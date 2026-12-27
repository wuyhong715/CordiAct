// Port of the local path in Codex rust-v0.180.0 exec-server-cli/src/command.rs.
import { spawn } from "node:child_process";
import { once } from "node:events";
import { appHome, System, type Settings } from "@cordiact/agent";
import type { Args } from "./args.ts";

export function websocketOptions(args: Args) {
  return Object.fromEntries(
    Object.entries(args.v).filter(([key]) => key.startsWith("ws-")),
  );
}

export async function executor(
  args: Args,
  binary: string,
  signal: AbortSignal,
) {
  const { v } = args;
  if (v.remote || args.route === "exec-server forward")
    throw Error("此构建尚未接入远端执行环境注册");
  const system = new System(binary, args.root, appHome());
  let prefer: unknown;
  try {
    if (v["strict-config"] || args.init.overrides.length) {
      const settings = await system.call<Settings>(
        "initialize",
        args.init,
        signal,
      );
      prefer = settings.features?.prefer_mxc;
    }
  } finally {
    await system.close();
  }
  const options = {
    listen: v.listen,
    auth: websocketOptions(args),
    "concurrent-requests": v["concurrent-requests"],
    "linux-sandbox-pid-namespace": v["linux-sandbox-pid-namespace"],
    "linux-sandbox-transparent-tcp": v["linux-sandbox-transparent-tcp"],
    "tcp-upstream-proxy": v["tcp-upstream-proxy"],
    "proxy-private-ips-via-upstream":
      v["proxy-private-ips-via-upstream"] ||
      /^(true|1)$/i.test(
        process.env.CODEX_EXEC_SERVER_PROXY_PRIVATE_IPS_VIA_UPSTREAM ?? "",
      ),
    "prefer-mxc": prefer,
  };
  const home = appHome();
  signal.throwIfAborted();
  const child = spawn(binary, ["--executor", JSON.stringify(options)], {
    cwd: args.root,
    stdio: "inherit",
    env: { ...process.env, CODEX_HOME: home, CORDIACT_HOME: home },
  });
  const stop = () => child.kill("SIGTERM");
  signal.addEventListener("abort", stop, { once: true });
  try {
    const [code] = await once(child, "close");
    process.exitCode = signal.aborted ? 130 : (code ?? 1);
  } finally {
    signal.removeEventListener("abort", stop);
  }
}
