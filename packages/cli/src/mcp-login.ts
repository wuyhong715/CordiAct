// Port of Codex rust-v0.180.0 cli/src/mcp_login.rs (Apache-2.0).
import { spawn } from "node:child_process";
import { appHome, System, aborted } from "@cordiact/agent";
import type { Args } from "./args.ts";
import { safe } from "./sanitize.ts";

export interface Authorization {
  authorizationUrl: string;
  callbackId?: number;
}
interface Discovery {
  supported: boolean;
  scopes?: string[] | null;
  callback?: string | null;
}
export async function discover(
  system: System,
  url: string,
  registered: boolean,
  signal: AbortSignal,
) {
  return system.call<Discovery>("mcp/discover", { url, registered }, signal);
}

// No readline history, terminal echo or logging of a pasted OAuth response.
// Restore immediately if the regular loopback callback wins the race.
async function readRedirect(signal: AbortSignal) {
  const input = process.stdin;
  const raw = input.isRaw;
  const pending = Promise.withResolvers<string>();
  let line = "";
  const fail = () => pending.reject(Error("未收到完整回调地址"));
  const stop = () => pending.reject(aborted());
  const chunk = (data: Buffer) => {
    for (const c of data.toString("utf8")) {
      if (c === "\x03") return stop();
      if (c === "\x04") return fail();
      if (c === "\n" || c === "\r")
        return line.trim() ? pending.resolve(line.trim()) : fail();
      if (c === "\x7f" || c === "\b") line = line.slice(0, -1);
      else if (c === "\x15") line = "";
      else if (c >= " ") line += c;
      if (line.length > 65536) return fail();
    }
  };
  signal.throwIfAborted();
  try {
    if (input.isTTY) input.setRawMode(true);
    signal.addEventListener("abort", stop, { once: true });
    input.on("data", chunk).once("end", fail).once("error", fail);
    return await pending.promise;
  } finally {
    input.pause();
    input.off("data", chunk).off("end", fail).off("error", fail);
    signal.removeEventListener("abort", stop);
    if (input.isTTY) input.setRawMode(!!raw);
    line = "";
  }
}

export async function authorize(
  args: Args,
  system: System,
  name: string,
  signal: AbortSignal,
  scopes?: string[],
) {
  const manual = !!args.v["no-browser"];
  const local = new AbortController();
  const linked = AbortSignal.any([local.signal, signal]);
  let input: Promise<void> | undefined;
  let inputError: unknown;
  try {
    await system.call<unknown, Authorization>(
      "mcp/login",
      {
        server: name,
        scopes,
        registration: args.v["oauth-client-registration"],
        manual,
      },
      linked,
      ({ authorizationUrl, callbackId }) => {
        process.stdout.write(
          "Authorize the MCP server by opening this URL in your browser:\n" +
            safe(authorizationUrl) +
            "\n\n",
        );
        if (manual) {
          process.stderr.write(
            "登录后粘贴完整回调地址并按回车，输入不会回显。\n",
          );
          input = readRedirect(linked)
            .then(async (url) => {
              await system.call(
                "mcp/redirect",
                { server: name, callbackId, url },
                linked,
              );
            })
            .catch((e) => {
              if (!linked.aborted) {
                inputError = e;
                local.abort();
              }
            });
        } else if (
          (process.env.DISPLAY || process.env.WAYLAND_DISPLAY) &&
          /^https?:\/\//i.test(authorizationUrl)
        ) {
          const browser = spawn("/usr/bin/xdg-open", [authorizationUrl], {
            stdio: "ignore",
            detached: true,
          });
          browser.on("error", () => {});
          browser.unref();
        }
      },
    );
  } catch (e) {
    throw inputError ?? e;
  } finally {
    local.abort();
    await input;
  }
}

export async function authorizeAdded(
  args: Args,
  name: string,
  signal: AbortSignal,
  scopes?: string[],
) {
  // Re-read the just-written config without mutating any live client cache.
  const fresh = new System(process.env.CORDIACT_SYSTEM!, args.root, appHome());
  try {
    await fresh.call("initialize", args.init, signal);
    await authorize(args, fresh, name, signal, scopes);
  } finally {
    await fresh.close();
  }
}
