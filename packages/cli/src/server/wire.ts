// Codex rust-v0.180.0 app-server-transport/src/transport (Apache-2.0).
// Unix and TCP both use one complete JSON document per WebSocket message.
import { once, on } from "node:events";
import { isIP, createConnection } from "node:net";
import { lstat, realpath } from "node:fs/promises";
import { join, resolve } from "node:path";
import WebSocket from "ws";
import { appHome, aborted } from "@cordiact/agent";
import { MAX_FRAME, frames, type Wire } from "./connection.ts";

export function localSocket(file?: string) {
  return file
    ? resolve(file)
    : join(appHome(), "app-server-control", "app-server-control.sock");
}
export function loopback(host: string) {
  return (
    host === "[::1]" ||
    host === "::1" ||
    host === "localhost" ||
    (isIP(host) === 4 && host.startsWith("127."))
  );
}

export function wire(ws: WebSocket): Wire {
  // Attach before awaiting initialization. The peer can send its first
  // initialize frame directly after the upgrade response.
  const events = on(ws, "message", {
    close: ["close"],
    highWaterMark: 16,
    lowWaterMark: 4,
  });
  ws.on("error", () => ws.terminate());
  async function* messages() {
    for await (const [raw, binary] of events) {
      if (binary) {
        ws.close(1003, "expected text");
        return;
      }
      yield raw.toString("utf8");
    }
  }
  return {
    messages: messages(),
    send: (data) => {
      if (ws.readyState !== WebSocket.OPEN) return;
      if (
        ws.bufferedAmount > MAX_FRAME ||
        Buffer.byteLength(data) > MAX_FRAME
      ) {
        ws.close(1009, "message too large");
        return;
      }
      ws.send(data, (e) => {
        if (e) ws.terminate();
      });
    },
    close: () => {
      if (ws.readyState === WebSocket.OPEN) ws.close(1000);
      if (ws.readyState !== WebSocket.CLOSED)
        setTimeout(() => ws.terminate(), 1500).unref();
    },
  };
}

export async function connect(
  endpoint: string,
  signal: AbortSignal,
  tokenEnv?: string,
  timeout = 10_000,
) {
  const unix = endpoint.startsWith("unix://");
  let url: string;
  let socketPath: string | undefined;
  const headers: Record<string, string> = {};
  if (unix) {
    if (tokenEnv) throw Error("--remote-auth-token-env 只支持 WebSocket 地址");
    const path = localSocket(endpoint.slice(7));
    const alias = await lstat(path);
    const physical = alias.isSymbolicLink() ? await realpath(path) : path;
    const file = await lstat(physical);
    if (
      !file.isSocket() ||
      file.uid !== process.geteuid?.() ||
      alias.uid !== file.uid ||
      (file.mode & 0o022) !== 0
    )
      throw Error("无效的本地服务套接字");
    // Avoid URL parsing of a filesystem path (spaces, %, # and : are legal).
    socketPath = physical;
    url = "ws://localhost/rpc";
  } else {
    const address = new URL(endpoint);
    if (
      !["ws:", "wss:"].includes(address.protocol) ||
      address.username ||
      address.password ||
      address.hash
    )
      throw Error("请使用 ws://、wss:// 或 unix:// 地址");
    if (tokenEnv) {
      if (address.protocol !== "wss:" && !loopback(address.hostname))
        throw Error("传递远程访问凭据需要 wss:// 或本机回环地址");
      if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(tokenEnv))
        throw Error("无效的环境变量名");
      const token = process.env[tokenEnv]?.trim();
      if (!token || !/^[\x21-\x7e]+$/.test(token))
        throw Error("远程服务令牌为空或格式无效");
      headers.Authorization = "Bearer " + token;
    }
    url = address.toString();
  }
  signal.throwIfAborted();
  const ws = new WebSocket(url, {
    headers,
    ...(socketPath
      ? { createConnection: () => createConnection(socketPath!) }
      : {}),
    followRedirects: false,
    handshakeTimeout: timeout,
    perMessageDeflate: false,
    maxPayload: MAX_FRAME,
  });
  const stop = () => ws.terminate();
  ws.on("error", () => {});
  signal.addEventListener("abort", stop, { once: true });
  ws.once("close", () => signal.removeEventListener("abort", stop));
  try {
    await once(ws, "open");
    signal.throwIfAborted();
    return wire(ws);
  } catch (e) {
    stop();
    if (signal.aborted) throw aborted();
    throw e;
  }
}

export async function proxy(path: string | undefined, signal: AbortSignal) {
  const connection = await connect("unix://" + (path ?? ""), signal);
  const out = async () => {
    for await (const line of connection.messages)
      if (
        line != null &&
        !process.stdout.write(JSON.stringify(JSON.parse(line)) + "\n")
      )
        await once(process.stdout, "drain");
  };
  const input = async () => {
    for await (const line of frames(process.stdin)) {
      if (line == null) throw Error("frame exceeds 64 MiB");
      if (line.trim()) connection.send(line);
    }
  };
  try {
    await Promise.race([input(), out()]);
  } finally {
    connection.close();
    process.stdin.destroy();
  }
}
