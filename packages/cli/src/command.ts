// Adapted from OpenAI Codex rust-v0.180.0 cli/src/debug_sandbox.rs and
// app-server/src/command_exec.rs (Apache-2.0).
import { randomUUID } from "node:crypto";
import { realpath } from "node:fs/promises";
import { isAbsolute } from "node:path";
import type { CommandExecResponse } from "@codex-v2/CommandExecResponse";
import { System, object, string, integer, type Dict } from "@cordiact/agent";
import type { Args } from "./args.ts";
import type { Host } from "./server/session.ts";
import { answer } from "./server/connection.ts";

type Channel = "stdout" | "stderr";
type Frame = { type: "ready" } | { type: Channel; data: string };
type Output = { exitCode: number };
type Running = {
  system: System;
  tty: boolean;
  stdin: boolean;
  ready: ReturnType<typeof Promise.withResolvers<boolean>>;
  cancel: AbortController;
  done?: Promise<CommandExecResponse>;
};

const size = (value: unknown) => {
  const s = object(value);
  return {
    rows: integer(s.rows ?? 0, 0, 1, 65535),
    cols: integer(s.cols ?? 0, 0, 1, 65535),
  };
};
function policy(init: Args["init"], p: Dict) {
  const selected = {
    ...init,
    interactive: false,
    overrides: [...init.overrides],
  };
  if (p.permissionProfile != null) {
    if (p.sandboxPolicy != null)
      throw Error("permissionProfile conflicts with sandboxPolicy");
    selected.sandbox = undefined;
    selected.permission_profile = string(p.permissionProfile);
  } else if (p.sandboxPolicy != null) {
    const sp = object(p.sandboxPolicy);
    selected.permission_profile = undefined;
    if (sp.type === "readOnly" && !sp.networkAccess)
      selected.sandbox = "read-only";
    else if (sp.type === "dangerFullAccess")
      selected.sandbox = "danger-full-access";
    else if (sp.type === "workspaceWrite") {
      selected.sandbox = "workspace-write";
      if (
        !Array.isArray(sp.writableRoots) ||
        sp.writableRoots.some(
          (path) => typeof path !== "string" || !isAbsolute(path),
        )
      )
        throw Error("invalid writableRoots");
      selected.overrides.push(
        "sandbox_workspace_write.writable_roots=" +
          JSON.stringify(sp.writableRoots),
        "sandbox_workspace_write.network_access=" + (sp.networkAccess === true),
        "sandbox_workspace_write.exclude_tmpdir_env_var=" +
          (sp.excludeTmpdirEnvVar === true),
        "sandbox_workspace_write.exclude_slash_tmp=" +
          (sp.excludeSlashTmp === true),
      );
    } else throw Error("unsupported sandbox policy");
  }
  return selected;
}

export class Commands {
  readonly #active = new Map<string, Running>();
  async handle(host: Host, method: string, p: Dict) {
    const key = p.processId == null ? undefined : string(p.processId);
    if (key !== undefined && !key.trim()) throw Error("empty processId");
    if (method !== "command/exec") {
      const live = key && this.#active.get(key);
      if (!live || !(await live.ready.promise))
        throw Error("no such running process");
      let control: Dict;
      if (method === "command/exec/terminate") control = { type: "terminate" };
      else if (method === "command/exec/resize") {
        if (!live.tty) throw Error("cannot resize a pipe");
        control = { type: "resize", size: size(p.size) };
      } else {
        if (!live.stdin) throw Error("stdin is closed");
        const data = p.deltaBase64 == null ? "" : string(p.deltaBase64);
        if (!data && p.closeStdin !== true)
          throw Error("expected stdin data or closeStdin");
        control = { type: "write", data, close: p.closeStdin === true };
      }
      const result = await live.system.call("process/control", control);
      if (control.close) live.stdin = false;
      return answer(result);
    }
    if (!Array.isArray(p.command) || !p.command.length)
      throw Error("expected non-empty command");
    const argv = p.command.map((v) => string(v));
    const tty = p.tty === true,
      stdin = tty || p.streamStdin === true,
      stream = tty || p.streamStdoutStderr === true;
    if ((stream || stdin) && !key)
      throw Error("processId is required for streaming");
    const id = key ?? randomUUID();
    if (this.#active.has(id)) throw Error("duplicate processId");
    if (this.#active.size >= 32) throw Error("too many running commands");
    if (!tty && p.size != null) throw Error("size requires a PTY");
    if (p.timeoutMs != null && p.disableTimeout)
      throw Error("conflicting timeout options");
    if (p.outputBytesCap != null && p.disableOutputCap)
      throw Error("conflicting output limits");
    const timeout =
      p.disableTimeout === true
        ? 0
        : integer(p.timeoutMs, 10000, 1, 2147483647);
    const cap =
      p.disableOutputCap === true
        ? Infinity
        : integer(p.outputBytesCap, 1024 * 1024);
    const init = policy(host.args.init, p);
    const params = {
      argv,
      tty,
      stdin_open: stdin,
      env: p.env ?? undefined,
      size: p.size != null ? size(p.size) : undefined,
    };
    const cwd = p.cwd == null ? host.args.root : string(p.cwd);
    if (!isAbsolute(cwd)) throw Error("expected absolute cwd");
    const system = new System(host.binary, await realpath(cwd), host.home);
    const cancel = new AbortController();
    const live: Running = {
      system,
      tty,
      stdin,
      cancel,
      ready: Promise.withResolvers<boolean>(),
    };
    this.#active.set(id, live);
    const collect: Record<Channel, Buffer[]> = { stdout: [], stderr: [] };
    const counts = { stdout: 0, stderr: 0 };
    let timer: NodeJS.Timeout | undefined;
    let timedOut = false;
    const onFrame = (event: Frame) => {
      if (event.type === "ready") {
        live.ready.resolve(true);
        if (timeout)
          timer = setTimeout(() => {
            timedOut = true;
            cancel.abort();
          }, timeout);
        return;
      }
      const channel = event.type;
      const bytes = Buffer.from(event.data, "base64");
      const remaining = cap - counts[channel];
      if (remaining <= 0) return;
      const data = bytes.subarray(0, remaining);
      counts[channel] += data.length;
      if (stream) {
        host.rpc.notify("command/exec/outputDelta", {
          processId: id,
          stream: channel,
          deltaBase64: data.toString("base64"),
          capReached: bytes.length >= remaining,
        });
      } else collect[channel].push(data);
    };
    live.done = (async () => {
      let exitCode = 124;
      try {
        await system.call("initialize", init, cancel.signal);
        const value = await system.call<Output, Frame>(
          "process/stream",
          params,
          cancel.signal,
          onFrame,
        );
        exitCode = value.exitCode;
      } catch (e) {
        if (!timedOut) throw e;
      } finally {
        live.ready.resolve(false);
        clearTimeout(timer);
        this.#active.delete(id);
        await system.close();
      }
      return {
        exitCode,
        stdout: Buffer.concat(collect.stdout).toString(),
        stderr: Buffer.concat(collect.stderr).toString(),
      };
    })();
    // Completion is deferred so the same connection can still send control frames.
    return answer(live.done);
  }
  async close() {
    const active = [...this.#active.values()];
    for (const child of active) child.cancel.abort();
    await Promise.allSettled(active.map((c) => c.done));
  }
}

export async function sandbox(args: Args, system: System, signal: AbortSignal) {
  const argv = args.words;
  if (!argv.length) throw Error("用法  cordiact sandbox -- 程序 [参数...]");
  const input = process.stdin,
    output = process.stdout;
  const tty = !!input.isTTY && !!output.isTTY;
  const dimensions = () => ({
    rows: output.rows || 24,
    cols: output.columns || 80,
  });
  const controller = new AbortController();
  const active = AbortSignal.any([signal, controller.signal]);
  const control = (command: Dict) =>
    system.call("process/control", command, active);
  const resize = () =>
    void control({ type: "resize", size: dimensions() }).catch(() => {});
  const send = (data: Buffer, close: boolean) => {
    input.pause();
    void control({ type: "write", data: data.toString("base64"), close }).then(
      () => {
        if (!active.aborted && !close) input.resume();
      },
      () => input.pause(),
    );
  };
  const chunk = (b: Buffer) => send(b, false);
  const end = () => send(Buffer.alloc(0), true);
  let attached = false;
  const raw = input.isRaw;
  try {
    const result = await system.call<Output, Frame>(
      "process/stream",
      {
        argv,
        tty,
        stdin_open: true,
        size: tty ? dimensions() : undefined,
      },
      active,
      (event) => {
        if (event.type === "ready") {
          attached = true;
          if (tty) {
            input.setRawMode(true);
            output.on("resize", resize);
          }
          if (input.readableEnded) end();
          else input.on("data", chunk).once("end", end).resume();
        } else process[event.type].write(Buffer.from(event.data, "base64"));
      },
    );
    process.exitCode = result.exitCode;
  } finally {
    controller.abort();
    if (attached) {
      input.off("data", chunk).off("end", end).pause();
      output.off("resize", resize);
      if (tty) input.setRawMode(raw);
    }
  }
}
