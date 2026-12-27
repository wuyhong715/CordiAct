// Port of Codex rust-v0.180.0 core/src/{tasks/user_shell,context/user_shell_command}.rs.
// Only the local user command path enters this service. It is never a model tool.
import { randomUUID } from "node:crypto";
import { StringDecoder } from "node:string_decoder";
import { System } from "../system.ts";
import { parseCommand, truncate } from "../tools/shell.ts";
import type { Turn } from "../turn.ts";
import { errorText, zeroUsage, type InputItem } from "../types.ts";
import { message, text } from "./context.ts";
import { interrupted } from "./history.ts";

type Frame = { type: "ready" } | { type: "stdout" | "stderr"; data: string };
export interface UserCommand {
  readonly command: string;
  readonly timeoutMs?: number;
  readonly binary: string;
  readonly init: object;
}

async function execute(
  turn: Turn,
  request: UserCommand,
  id: string,
  argv: string[],
  cancel: AbortSignal,
) {
  const { root, home } = turn.settings;
  // Like thread/shellCommand in Codex this is a direct local user action,
  // independent of the model sandbox. Never change the agent host's policy.
  const host = new System(request.binary, root, home);
  const timeout = request.timeoutMs ?? 3600000;
  const stop = new AbortController();
  const signal = AbortSignal.any([cancel, stop.signal]);
  const decoders = {
    stdout: new StringDecoder("utf8"),
    stderr: new StringDecoder("utf8"),
  };
  let timer: NodeJS.Timeout | undefined;
  let start = performance.now();
  let bytes = 0;
  let output = "";
  let capped = false;
  const send = (delta: string) => {
    if (!delta) return;
    output += delta;
    turn.ui.commandDelta?.(id, delta);
  };
  try {
    await host.call(
      "initialize",
      {
        ...request.init,
        sandbox: "danger-full-access",
        permission_profile: undefined,
        add_dir: [],
      },
      signal,
    );
    if (!timeout) return { code: -1, seconds: 0, output: "command timed out" };
    const result = await host.call<{ exitCode: number }, Frame>(
      "process/stream",
      { argv },
      signal,
      (frame) => {
        if (frame.type === "ready") {
          start = performance.now();
          timer = setTimeout(() => stop.abort(), timeout);
          return;
        }
        const buf = Buffer.from(frame.data, "base64");
        const available = Math.max(0, 1024 * 1024 - bytes);
        bytes += buf.length;
        if (available)
          send(decoders[frame.type].write(buf.subarray(0, available)));
        if (available < buf.length && !capped) {
          capped = true;
          send("\n[output truncated]\n");
        }
      },
    );
    send(decoders.stdout.end() + decoders.stderr.end());
    return {
      code: result.exitCode,
      seconds: (performance.now() - start) / 1000,
      output,
    };
  } catch (e) {
    return {
      code: -1,
      seconds: 0,
      output: cancel.aborted
        ? "command aborted by user"
        : stop.signal.aborted
          ? "command timed out"
          : "execution error: " + errorText(e),
    };
  } finally {
    clearTimeout(timer);
    await host.close();
  }
}

export async function userShell(
  turn: Turn,
  request: UserCommand,
  auxiliary?: AbortSignal,
) {
  if (
    turn.options.noEnvironment ||
    turn.options.isolated ||
    !turn.options.interactive ||
    turn.state.path !== "/root"
  )
    throw Error("shell is unavailable in this session");
  const raw = request.command.trim();
  if (!raw || raw.includes("\0")) throw Error("invalid command");
  const { command, req, max } = parseCommand(turn, { cmd: raw });
  const id = randomUUID();
  const base = { id, type: "command_execution", command, userShell: raw };
  const { history } = turn;
  if (!auxiliary) turn.emit({ type: "turn.started" });
  try {
    if (!auxiliary)
      await history.flush({
        type: "task_started",
        turn_id: turn.id,
        user_shell_command: raw,
      });
    turn.item("item.started", { ...base, status: "in_progress" }, id, {
      cwd: req.workdir,
    });
    const { code, seconds, output } = await execute(
      turn,
      request,
      id,
      req.argv,
      auxiliary ?? turn.signal,
    );
    turn.item(
      "item.completed",
      {
        ...base,
        aggregated_output: output,
        exit_code: code,
        durationMs: Math.floor(seconds * 1000),
        status: code === 0 ? "completed" : "failed",
      },
      id,
      { cwd: req.workdir, argv: req.argv },
    );
    const context = message(
      "user",
      text(
        [
          "<user_shell_command>",
          "<command>",
          raw,
          "</command>",
          "<result>",
          "Exit code: " + code,
          "Duration: " + seconds.toFixed(4) + " seconds",
          "Output:",
          truncate(output, max),
          "</result>",
          "</user_shell_command>",
        ].join("\n"),
      ),
    );
    if (auxiliary) return context;
    history.markContext([context]);
    history.items.push(context);
    turn.signal.throwIfAborted();
    await history.complete(turn.id, "", zeroUsage());
    turn.emit({ type: "turn.completed", usage: zeroUsage() }, undefined, {
      userShell: true,
    });
  } catch (e) {
    if (auxiliary) throw e;
    const reason = turn.signal.aborted ? interrupted : errorText(e);
    await history
      .flush({ type: "turn_aborted", turn_id: turn.id, reason })
      .catch(() => {});
    turn.emit({ type: "turn.failed", error: { message: reason } });
    throw e;
  }
}

// Active-turn commands send their UI events immediately. Only the model
// loop writes their context, after tool receipts and before the next sample.
export class AuxiliaryCommands {
  readonly #pending = new Set<Promise<void>>();
  readonly #items: InputItem[] = [];
  readonly #stop = new AbortController();
  readonly #started = Promise.withResolvers<void>();
  accepting = true;
  start() {
    this.#started.resolve();
  }
  add(turn: Turn, request: UserCommand, acknowledged?: Promise<void>) {
    if (!this.accepting || turn.signal.aborted) throw Error("turn is ending");
    if (this.#pending.size >= 8) throw Error("too many active user commands");
    const signal = AbortSignal.any([turn.signal, this.#stop.signal]);
    // Reserve a slot now, but don't emit events or launch a process before
    // the user's input has been committed and the editor has its reply.
    const task = Promise.all([this.#started.promise, acknowledged])
      .then(() => {
        if (signal.aborted) return;
        return turn.state.plugins.get("user-shell")(turn, request, signal);
      })
      .then((item) => {
        if (item) this.#items.push(item);
      })
      .catch((e) => turn.ui.notice(errorText(e)))
      .finally(() => this.#pending.delete(task));
    this.#pending.add(task);
  }
  async drain() {
    while (this.#pending.size) await Promise.all([...this.#pending]);
    return this.#items.splice(0);
  }
  async close() {
    this.accepting = false;
    this.#stop.abort();
    this.#started.resolve();
    return this.drain();
  }
}
