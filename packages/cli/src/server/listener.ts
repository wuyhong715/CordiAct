// Adapted from Codex rust-v0.181.0-alpha.32 app-server-transport/src/transport/{websocket,daemon}.
// Authority for a remote connection comes from the upgrade, never an RPC field.
import { createHash } from "node:crypto";
import { createServer } from "node:http";
import { once } from "node:events";
import { isIP, createConnection } from "node:net";
import {
  chmod,
  lstat,
  mkdir,
  unlink,
  symlink,
  readlink,
  realpath,
} from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import type { Duplex } from "node:stream";
import { WebSocketServer } from "ws";
import { System, appHome, type Settings, errorText } from "@cordiact/agent";
import type { Args } from "../args.ts";
import { websocketOptions } from "../executor.ts";
import { safe } from "../sanitize.ts";
import { MAX_FRAME, type Wire } from "./connection.ts";
import { loopback, localSocket, wire } from "./wire.ts";
import { WebHost } from "./web-host.ts";

function deny(socket: Duplex, code: number) {
  const message =
    code === 401 ? "Unauthorized" : code === 403 ? "Forbidden" : "Bad Request";
  socket.end(
    "HTTP/1.1 " +
      code +
      " " +
      message +
      "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n",
  );
}

async function prepareSocket(path: string) {
  const dir = dirname(path);
  await mkdir(dir, { recursive: true, mode: 0o700 });
  const folder = await lstat(dir);
  if (
    !folder.isDirectory() ||
    ![0, process.geteuid?.()].includes(folder.uid) ||
    ((folder.mode & 0o022) !== 0 && (folder.mode & 0o1000) === 0)
  )
    throw Error("Unix socket directory must be private or sticky");
  // Match codex-uds' sandbox-excluded directory and hashed, canonical alias.
  // Keeping the physical socket here also works for long CORDIACT_HOME paths.
  const uid = process.geteuid!();
  const root = join(await realpath("/tmp"), "codex-daemon-" + uid);
  await mkdir(root, { mode: 0o700, recursive: true });
  const info = await lstat(root);
  if (!info.isDirectory() || info.uid !== uid || (info.mode & 0o777) !== 0o700)
    throw Error("unsafe app-server socket directory");
  const key = join(await realpath(dir), basename(path));
  const physical = join(root, createHash("sha256").update(key).digest("hex"));
  const link = await lstat(path).catch((e: NodeJS.ErrnoException) => {
    if (e.code !== "ENOENT") throw e;
  });
  if (
    link &&
    (!link.isSymbolicLink() ||
      link.uid !== uid ||
      (await readlink(path)) !== physical)
  )
    throw Error("refusing to replace existing socket path");
  await removeStale(physical);
  if (link) await unlink(path);
  return physical;
}
async function removeStale(path: string) {
  const old = await lstat(path, { bigint: true }).catch(
    (e: NodeJS.ErrnoException) => {
      if (e.code !== "ENOENT") throw e;
    },
  );
  if (!old) return;
  if (!old.isSocket() || old.uid !== BigInt(process.getuid!()))
    throw Error("refusing to replace existing socket path");
  // Never unlink a live listener or a socket replaced during this probe.
  const probe = createConnection(path);
  try {
    await once(probe, "connect");
    throw Error("already listening at " + path);
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== "ECONNREFUSED") throw e;
  } finally {
    probe.destroy();
  }
  const now = await lstat(path, { bigint: true });
  if (now.ino !== old.ino || now.dev !== old.dev)
    throw Error("socket path changed");
  await unlink(path);
}

function listenAddress(value: string) {
  const parsed = /^ws:\/\/(?:\[([\da-fA-F:]+)\]|([\d.]+)):(\d+)$/.exec(value);
  const host = parsed?.[1] ?? parsed?.[2];
  const port = Number(parsed?.[3]);
  if (!host || !isIP(host) || !Number.isInteger(port) || port > 65535)
    throw Error("--listen 需要 ws://IP:PORT、unix://PATH、stdio:// 或 off");
  return { host, port };
}

export async function listen(
  args: Args,
  binary: string,
  signal: AbortSignal,
  serve: (w: Wire, s: AbortSignal) => Promise<void>,
  shutdown?: () => void,
) {
  const value = args.v.listen!;
  const path = value.startsWith("unix://")
    ? localSocket(value.slice(7))
    : undefined;
  const addr = path || value === "off" ? undefined : listenAddress(value);
  const auth = websocketOptions(args);
  const protectedSocket = Object.keys(auth).length > 0;
  if (!addr && protectedSocket)
    throw Error("--ws-auth 需要 WebSocket 监听地址");
  if (addr && !loopback(addr.host) && !args.v["ws-auth"])
    throw Error("监听非回环地址需要 --ws-auth");
  const system = new System(binary, args.root, appHome());
  const web = process.env.CORDIACT_WEB_ROOT
    ? await WebHost.open(
        process.env.CORDIACT_WEB_ROOT,
        process.env.CORDIACT_WEB_TOKEN_FILE ?? join(appHome(), "web-token"),
        (
          process.env.CORDIACT_WEB_ORIGINS ??
          "http://127.0.0.1,http://localhost"
        )
          .split(",")
          .map((value) => value.trim())
          .filter(Boolean),
      )
    : undefined;
  const multiplex = new WebSocketServer({
    noServer: true,
    perMessageDeflate: false,
    maxPayload: MAX_FRAME,
  });
  const jobs = new Set<Promise<void>>();
  const peers = new Set<Duplex>();
  const http = createServer((req, res) => {
    if (web) {
      void web.request(req, res).catch(() => {
        if (!res.headersSent) res.statusCode = 500;
        res.end();
      });
      return;
    }
    const check = req.url === "/healthz" || req.url === "/readyz";
    res.statusCode =
      req.headers.origin != null
        ? 403
        : check && (req.method === "GET" || req.method === "HEAD")
          ? 200
          : 400;
    res.end();
  });
  http.on("connection", (s) => {
    peers.add(s);
    s.once("close", () => peers.delete(s));
    s.on("error", () => s.destroy());
  });
  http.on("upgrade", (req, socket, head) => {
    const webSocket = web && req.url?.split("?")[0] === "/ws";
    if (webSocket) {
      if (
        !web.originAllowed(req.headers.origin) ||
        !web.authorize(req.headers, req.url, false)
      )
        return deny(socket, 403);
    } else if (req.headers.origin != null) return deny(socket, 403);
    const stopping = req.url?.split("?")[0] === "/daemon/shutdown";
    if (stopping && (!path || !shutdown)) return deny(socket, 403);
    if (signal.aborted || peers.size > 128) return deny(socket, 400);
    void (async () => {
      if (protectedSocket && !webSocket) {
        const authorized = await system.call<boolean>(
          "transport/authorize",
          { authorization: req.headers.authorization },
          signal,
        );
        if (!authorized) return deny(socket, 401);
      }
      if (signal.aborted || socket.destroyed) return socket.destroy();
      multiplex.handleUpgrade(req, socket, head, (ws) => {
        if (stopping) {
          ws.on("error", () => ws.terminate());
          const limit = setTimeout(() => ws.terminate(), 3000);
          ws.once("close", () => clearTimeout(limit));
          ws.once("message", (data, binary) => {
            if (binary || data.toString() !== String(process.pid))
              return ws.close(1008);
            ws.send(String(process.pid), (error) => {
              if (error) return ws.terminate();
              const delay = setTimeout(() => shutdown?.(), 2000);
              ws.once("close", () => {
                clearTimeout(delay);
                shutdown?.();
              });
            });
          });
          return;
        }
        const transport = wire(ws);
        const child = new AbortController();
        const stop = () => child.abort();
        ws.once("close", stop);
        const job = serve(transport, AbortSignal.any([signal, child.signal]))
          .catch((e) => {
            if (!signal.aborted && !child.signal.aborted)
              process.stderr.write(safe(errorText(e)) + "\n");
          })
          .finally(() => {
            jobs.delete(job);
            transport.close();
          });
        jobs.add(job);
      });
    })().catch(() => deny(socket, 400));
  });
  let physical: string | undefined;
  let aliasCreated = false;
  try {
    await system.call<Settings>("initialize", args.init, signal);
    if (protectedSocket) await system.call("transport/auth", auth, signal);
    if (path) physical = await prepareSocket(path);
    signal.throwIfAborted();
    if (value !== "off") {
      http.listen(physical ? { path: physical } : addr!);
      await once(http, "listening");
      if (path && physical) {
        await chmod(physical, 0o600);
        await symlink(physical, path);
        aliasCreated = true;
      }
      const bound = http.address();
      if (web && bound && typeof bound !== "string") {
        const host = bound.address === "::" ? "127.0.0.1" : bound.address;
        const bracketed = host.includes(":") ? `[${host}]` : host;
        web.allowOrigin(`http://${bracketed}:${bound.port}`);
        web.allowOrigin(`http://localhost:${bound.port}`);
      }
      const url =
        typeof bound === "string"
          ? "unix://" + path
          : bound
            ? "ws://" +
              (bound.family === "IPv6"
                ? "[" + bound.address + "]"
                : bound.address) +
              ":" +
              bound.port
            : "";
      process.stderr.write(
        "CordiAct app-server listening on " + safe(url) + "\n",
      );
    }
    if (!signal.aborted) await once(signal, "abort");
  } finally {
    if (
      aliasCreated &&
      path &&
      (await readlink(path).catch(() => null)) === physical
    )
      await unlink(path).catch(() => {});
    if (http.listening) http.close();
    for (const peer of peers) peer.destroy();
    multiplex.close();
    await Promise.allSettled(jobs);
    await system.close();
  }
}
