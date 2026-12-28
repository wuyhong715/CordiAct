// Adapted from OpenAI Codex rust-v0.181.0-alpha.32 app-server-daemon/src/{lib,
// launch,settings,backend/pid}.rs. The PID backend talks only to the local
// Unix socket and launches a self-contained CordiAct package.
import { spawn } from "node:child_process";
import { once } from "node:events";
import { constants } from "node:fs";
import { open, rm } from "node:fs/promises";
import { dirname, join } from "node:path";
import { setTimeout as wait } from "node:timers/promises";
import { createInterface } from "node:readline/promises";
import { appHome, assets, record, System } from "@cordiact/agent";
import type { Args } from "../args.ts";
import { Client } from "./client.ts";
import { connect, localSocket } from "./wire.ts";
import {
  directory,
  managedPath,
  pin,
  readState,
  selected,
  writeAtomic,
  type Distribution,
} from "./managed.ts";

const endpoint = () => "unix://" + localSocket();
interface Identity {
  node: string;
  module: string;
  pid: number;
  start: string;
}
function features(args: Args, settings: unknown) {
  const values = new Map<string, string>();
  const apply = (raw: string) => {
    const match = /^features\.([a-zA-Z0-9_.-]+)\s*=\s*(true|false)$/.exec(
      raw.trim(),
    );
    if (!match) {
      if (raw.trim().startsWith("features."))
        throw Error("daemon requires a boolean feature toggle");
      return;
    }
    const key = match[1]!;
    if (
      !assets.features.some(
        (f) => f.name === key || key === f.name + ".enabled",
      )
    )
      throw Error("Unknown feature flag: " + key);
    values.set(key, match[2]!);
  };
  if (record(settings) && Array.isArray(settings.featureOverrides))
    for (const s of settings.featureOverrides)
      if (typeof s === "string") apply(s);
  for (const arg of args.init.overrides) apply(arg);
  return [...values]
    .sort()
    .map(([key, value]) => "features." + key + "=" + value);
}

export async function probe(signal: AbortSignal, timeout = 1000) {
  const client = await Client.open(
    endpoint(),
    signal,
    undefined,
    "cordiact_daemon",
    timeout,
  );
  try {
    const version =
      typeof client.info.userAgent === "string"
        ? client.info.userAgent.split(" ", 1)[0]?.split("/")[1]
        : null;
    if (!version) throw Error("missing daemon version");
    return version;
  } finally {
    client.close();
  }
}

class Backend {
  readonly state: string;
  readonly file: string;
  readonly pid: string;
  readonly settings: string;
  constructor(
    readonly home: string,
    readonly system: System,
    readonly signal: AbortSignal,
  ) {
    this.state = join(home, "app-server-daemon");
    this.file = join(this.state, "instance.json");
    this.pid = join(this.state, "daemon.pid");
    this.settings = join(this.state, "settings.json");
  }
  async lock() {
    const path = await directory(this.home, "app-server-daemon");
    const started = Date.now();
    while (
      !(await this.system.call<boolean>(
        "daemon/acquire",
        { path },
        this.signal,
      ))
    ) {
      if (Date.now() - started > 30000)
        throw Error("daemon operation timed out");
      await wait(50, undefined, { signal: this.signal });
    }
  }
  async current() {
    const identity = await readState(this.file);
    if (
      !record(identity) ||
      typeof identity.start !== "string" ||
      identity.pid !== (await readState(this.pid))
    )
      return;
    if (
      (await this.system.call("daemon/inspect", identity, this.signal)) !==
      identity.start
    )
      return;
    return identity as unknown as Identity;
  }
  async acknowledge(identity: Identity) {
    const signal = AbortSignal.any([this.signal, AbortSignal.timeout(3000)]);
    const socket = await connect(
      endpoint(),
      signal,
      undefined,
      1500,
      "/daemon/shutdown",
    );
    try {
      socket.send(String(identity.pid));
      for await (const line of socket.messages)
        return line === String(identity.pid);
      return false;
    } finally {
      socket.close();
    }
  }
  async stop(identity: Identity) {
    const accepted = await this.acknowledge(identity).catch(() => false);
    if (
      !accepted &&
      (await this.system.call("daemon/stop", identity, this.signal)) !==
        identity.start
    )
      throw Error("daemon changed before stop");
    const since = Date.now();
    while (
      (await this.system.call("daemon/inspect", identity, this.signal)) ===
      identity.start
    ) {
      if (Date.now() - since > 60000)
        throw Error("daemon is still shutting down");
      await wait(50, undefined, { signal: this.signal });
    }
    await rm(this.file, { force: true });
    await rm(this.pid, { force: true });
  }
  async start(root: string, dist: Distribution, flags: string[]) {
    this.signal.throwIfAborted();
    const output = await open(
      join(this.state, "daemon.stderr.log"),
      constants.O_WRONLY |
        constants.O_NOFOLLOW |
        constants.O_NONBLOCK |
        constants.O_CREAT |
        constants.O_APPEND,
      0o600,
    );
    const launch = () => {
      const env = {
        ...process.env,
        CORDIACT_HOME: this.home,
        CODEX_HOME: this.home,
        CORDIACT_SYSTEM: dist.binary,
        CORDIACT_MANAGED_DAEMON: "1",
        CORDIACT_WEB_ROOT:
          process.env.CORDIACT_WEB_ROOT ?? join(dirname(dist.module), "web"),
      };
      return spawn(
        dist.node,
        [
          dist.module,
          "app-server",
          "--listen",
          endpoint(),
          ...flags.flatMap((s) => ["-c", s]),
        ],
        {
          cwd: root,
          env,
          detached: true,
          stdio: ["ignore", "ignore", output.fd],
        },
      );
    };
    const child = await (async () => {
      try {
        const st = await output.stat();
        if (
          !st.isFile() ||
          st.uid !== process.getuid?.() ||
          st.nlink !== 1 ||
          st.mode & 0o077
        )
          throw Error("unsafe daemon log");
        return launch();
      } finally {
        await output.close();
      }
    })();
    try {
      if (!child.pid) await once(child, "spawn");
      const instance = {
        pid: child.pid!,
        node: dist.node,
        module: dist.module,
      };
      const start = await this.system.call<string | null>(
        "daemon/inspect",
        instance,
        this.signal,
      );
      if (!start) throw Error("could not identify daemon");
      await writeAtomic(this.file, { ...instance, start });
      await writeAtomic(this.pid, instance.pid);
      const since = Date.now();
      for (;;) {
        this.signal.throwIfAborted();
        if (
          child.exitCode !== null ||
          child.signalCode ||
          Date.now() - since > 18000
        )
          throw Error(
            "daemon could not start, see " +
              join(this.state, "daemon.stderr.log"),
          );
        const version = await probe(this.signal).catch(() => undefined);
        if (version && child.exitCode === null && !child.signalCode) {
          await writeAtomic(this.settings, {
            featureOverrides: flags,
            autoUpdateEnabled: false,
            remoteControlEnabled: false,
          });
          child.unref();
          return { pid: instance.pid, version };
        }
        await wait(60, undefined, { signal: this.signal });
      }
    } catch (e) {
      if (child.exitCode === null && !child.signalCode) child.kill("SIGTERM");
      throw e;
    }
  }
}

async function confirmReplace(signal: AbortSignal) {
  if (!process.stdin.isTTY || !process.stderr.isTTY)
    throw Error("replacing the managed package requires --yes");
  const rl = createInterface({ input: process.stdin, output: process.stderr });
  try {
    const result = await rl.question(
      "使用当前 CordiAct 版本替换后台服务并重启？[y/N] ",
      { signal },
    );
    return /^y(es)?$/i.test(result.trim());
  } finally {
    rl.close();
  }
}

export async function daemon(args: Args, binary: string, signal: AbortSignal) {
  const action = args.route.split(" ").at(-1);
  if (args.v["remote-control"] || action === "enable-remote-control")
    throw Error("remote control requires a hosted pairing service");
  const home = appHome();
  const system = new System(binary, args.root, home);
  const backend = new Backend(home, system, signal);
  try {
    await backend.lock();
    const managed = await backend.current();
    const existing = await probe(signal).catch(() => undefined);
    let distribution = await selected(home).catch((error) => {
      if (
        action === "stop" ||
        action === "version" ||
        (action === "update" && args.v["from-cli"] && args.v.yes)
      )
        return;
      throw error;
    });
    const info = (status: string, version?: string, pid?: number) => ({
      status,
      backend: pid || managed ? "pid" : undefined,
      pid,
      managedCodexPath: managedPath(home),
      managedCodexVersion: distribution?.version ?? null,
      socketPath: localSocket(),
      cliVersion: assets.version,
      appServerVersion: version,
    });
    if (action === "version") {
      if (!existing) throw Error("failed to connect to " + localSocket());
      return info("running", existing);
    }
    if (action === "disable-remote-control")
      return {
        status: "alreadyDisabled",
        backend: managed ? "pid" : undefined,
        remoteControlEnabled: false,
        socketPath: localSocket(),
        cliVersion: assets.version,
        appServerVersion: existing,
      };
    if (action === "start" && existing) return info("alreadyRunning", existing);
    if (existing && !managed)
      throw Error("app server is running but is not managed by CordiAct");
    if (action === "stop") {
      if (managed) await backend.stop(managed);
      return info(managed ? "stopped" : "notRunning");
    }
    const flags = features(args, await readState(backend.settings));
    const update = action === "update";
    if (update && !args.v["from-cli"])
      return {
        status: "unsupported",
        managedCodexPath: managedPath(home),
        installedVersion: distribution?.version ?? null,
        runningVersion: existing ?? null,
        message:
          "No hosted update channel. Use app-server daemon update --from-cli.",
      };
    if (
      update &&
      distribution &&
      !args.v.yes &&
      !(await confirmReplace(signal))
    )
      return;
    if (action === "start" && managed)
      throw Error("managed daemon is not ready");
    if (!distribution || update) distribution = await pin(home, binary, signal);
    else distribution = (await selected(home, true))!;
    if (managed && (action === "restart" || update))
      await backend.stop(managed);
    const running =
      update && !managed
        ? undefined
        : action === "bootstrap" && existing
          ? { version: existing, pid: managed?.pid }
          : await backend.start(args.root, distribution, flags);
    if (update)
      return {
        status: "updated",
        managedCodexPath: managedPath(home),
        installedVersion: distribution.version,
        runningVersion: running?.version ?? null,
        message: "Pinned the installed CordiAct distribution.",
      };
    if (action === "bootstrap") {
      const { pid: _, ...state } = info(
        "bootstrapped",
        running!.version,
        running!.pid,
      );
      return {
        ...state,
        autoUpdateEnabled: false,
        remoteControlEnabled: false,
      };
    }
    return info(
      action === "restart" ? "restarted" : "started",
      running!.version,
      running!.pid,
    );
  } finally {
    await system.close();
  }
}
