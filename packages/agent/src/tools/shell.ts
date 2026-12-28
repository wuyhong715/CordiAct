// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/tools/handlers/
// unified_exec.rs and shell_spec.rs (Apache-2.0).
import { quote } from "../loop/activities.ts";
import { randomBytes } from "node:crypto";
import { resolve } from "node:path";
import {
  describePermissions,
  preparePermissions,
  shellSpec,
} from "./permissions.ts";
import {
  owned,
  processId,
  processLifecycle,
  type ShellTask,
} from "./background.ts";
import { directSpec } from "../assets.ts";
import { integer, object, string, type Dict } from "../types.ts";
import type { Turn } from "../turn.ts";
import type { Definition, Outcome } from "./router.ts";

export interface Execution {
  output: string;
  bytes: number;
  wall_time: number;
  exit_code: number | null;
  session_id?: number;
}
interface Inspection {
  decision: "allow" | "forbidden" | "prompt" | "prompt-user";
  matched: boolean;
  dangerous: boolean;
  commands: string[][] | null;
}
const safePrograms = new Set([
  "pwd",
  "ls",
  "cat",
  "head",
  "tail",
  "wc",
  "whoami",
  "id",
  "uname",
  "which",
  "realpath",
  "dirname",
  "basename",
  "date",
  "echo",
  "printf",
  "true",
  "false",
]);
function trustedRead(check: Inspection) {
  return (
    !!check.commands?.length &&
    check.commands.every(([name, ...args]) => {
      if (!name) return false;
      if (name === "git")
        return (
          ["status", "log", "diff", "show", "rev-parse", "ls-files"].includes(
            args[0] ?? "",
          ) &&
          args.every(
            (a) =>
              !a.startsWith("--exec") &&
              !a.startsWith("--ext-diff") &&
              !a.startsWith("--output"),
          )
        );
      if (name === "rg")
        return args.every(
          (a) => !a.startsWith("--pre") && !a.startsWith("--hostname-bin"),
        );
      return safePrograms.has(name);
    })
  );
}
export function truncate(value: string, limit: number) {
  const buf = Buffer.from(value);
  if (buf.length <= limit * 4) return value;
  const n = Math.max(0, limit * 2 - 36);
  return (
    buf.toString("utf8", 0, n) +
    "\n… " +
    Math.ceil((buf.length - 2 * n) / 4) +
    " tokens truncated …\n" +
    buf.toString("utf8", buf.length - n)
  );
}

function format(exec: Execution, max: number): Outcome {
  const chunk_id = randomBytes(3).toString("hex");
  const elapsed = Number(exec.wall_time.toFixed(4));
  const tokens = Math.ceil(exec.bytes / 4);
  const output = truncate(exec.output, max);
  const lines = [
    "Chunk ID: " + chunk_id,
    "Wall time: " + elapsed + " seconds",
    exec.session_id !== undefined
      ? "Process running with session ID " + exec.session_id
      : "Process exited with code " + exec.exit_code,
    "Original token count: " + tokens,
    "Output:",
    output,
  ];
  return {
    output: lines.join("\n"),
    value: {
      chunk_id,
      wall_time_seconds: exec.wall_time,
      ...(exec.session_id !== undefined
        ? { session_id: exec.session_id }
        : { exit_code: exec.exit_code }),
      original_token_count: tokens,
      output,
    },
  };
}
function commandEvent(
  turn: Turn,
  task: ShellTask,
  status: "in_progress" | "completed" | "failed" | "declined",
  exit_code: number | null = null,
) {
  turn.item(
    status === "in_progress" ? "item.started" : "item.completed",
    {
      id: task.id,
      type: "command_execution",
      command: task.command,
      aggregated_output: task.output,
      exit_code,
      status,
    },
    task.sourceId,
    { cwd: task.cwd, argv: task.argv, processId: String(task.processId) },
  );
}
function collect(turn: Turn, task: ShellTask, result: Execution, max: number) {
  task.output = truncate(task.output + result.output, 10000);
  if (result.session_id !== undefined) {
    if (turn.state.processes.get(result.session_id) !== task)
      throw Error("process was stopped");
    return format({ ...result, session_id: task.processId }, max);
  } else
    commandEvent(
      turn,
      task,
      result.exit_code === 0 ? "completed" : "failed",
      result.exit_code,
    );
  return format(result, max);
}
function argvFor(settings: { shell: string }, input: Dict) {
  const shell =
    input.shell == null ? settings.shell : string(input.shell, "shell");
  if (!/^\/(?:usr\/)?bin\/(?:bash|sh|zsh)$/.test(shell))
    throw Error("unsupported shell");
  if (input.login != null && typeof input.login !== "boolean")
    throw Error("login must be a boolean");
  if (input.tty != null && typeof input.tty !== "boolean")
    throw Error("tty must be a boolean");
  return [
    shell,
    input.login === false ? "-c" : "-lc",
    string(input.cmd, "cmd"),
  ];
}
const denied =
  'exec_command failed: CreateProcess { message: "Rejected(\\"approval request failed\\")" }';

// The recorded-review path uses the same preparation without dispatch.
export function parseCommand(turn: Turn, input: Dict) {
  const argv = argvFor(turn.settings, input);
  const command = argv.map(quote).join(" ");
  const workdir = resolve(
    turn.settings.root,
    input.workdir == null ? "." : string(input.workdir, "workdir"),
  );
  const max = integer(
    input.max_output_tokens,
    Math.floor(
      turn.model.truncation_policy.limit /
        (turn.model.truncation_policy.mode === "bytes" ? 4 : 1),
    ),
    1,
    1000000,
  );
  const req = {
    argv,
    workdir,
    tty: !!input.tty,
    yield_time_ms: integer(input.yield_time_ms, 10000, 0, 3600000),
  };

  return { command, req, max };
}
export async function inspectCommand(
  turn: Turn,
  input: Dict,
  argv: string[],
  signal: AbortSignal,
) {
  const check = await turn.system.call<Inspection>(
    "process/inspect",
    { argv },
    signal,
  );
  if (check.decision === "forbidden") throw Error("command forbidden by rules");
  const requested = input.sandbox_permissions ?? "use_default";
  const scoped = requested === "with_additional_permissions";
  if (
    requested !== "require_escalated" &&
    requested !== "use_default" &&
    !scoped
  )
    throw Error("invalid sandbox_permissions");
  if (scoped && !turn.settings.features?.exec_permission_approvals)
    throw Error("exec_permission_approvals is disabled");
  if (!scoped && input.additional_permissions != null)
    throw Error("additional_permissions requires with_additional_permissions");
  if (
    scoped &&
    (turn.settings.approval === "never" ||
      (!turn.options.interactive && !turn.automatic))
  )
    throw Error(denied);
  const extra = scoped
    ? await preparePermissions(turn, input.additional_permissions, signal)
    : undefined;
  const full = turn.settings.sandbox === "danger-full-access";
  const escalated = !full && requested === "require_escalated";
  const prompt =
    scoped ||
    check.decision !== "allow" ||
    escalated ||
    (!full && check.dangerous && !check.matched) ||
    (turn.settings.approval === "untrusted" &&
      !check.matched &&
      !trustedRead(check));

  return { check, prompt, requested, extra, escalated, full };
}

async function execute(
  turn: Turn,
  input: Dict,
  signal: AbortSignal,
  sourceId: string,
): Promise<Outcome> {
  const { command, req, max } = parseCommand(turn, input);
  const { argv, workdir } = req;
  const task = {
    id: turn.next(),
    processId: processId(),
    command,
    argv,
    raw: argv[2]!,
    cwd: workdir,
    output: "",
    sourceId,
  };
  commandEvent(turn, task, "in_progress");
  processLifecycle(turn.state).transition(task, "started");
  try {
    const { check, prompt, extra, escalated, full } = await inspectCommand(
      turn,
      input,
      argv,
      signal,
    );
    const ask = (unsandboxed: boolean) =>
      turn.approve(
        {
          kind: "command",
          argv,
          tty: req.tty,
          userOnly: check.decision === "prompt-user",
          sourceId,
          title: unsandboxed ? "在沙盒外执行命令" : "执行命令",
          command,
          cwd: workdir,
          permissions: extra,
          detail:
            command +
            "\n" +
            workdir +
            (extra ? "\n仅此命令\n" + describePermissions(extra) : ""),
          unsandboxed,
          explanation:
            typeof input.justification === "string"
              ? input.justification
              : undefined,
        },
        signal,
      );
    if (prompt && !(await ask(escalated || full))) throw Error(denied);
    const run = async (escalated: boolean, approved: boolean) => {
      let registered: number | undefined;
      let result: Execution | undefined;
      try {
        result = await turn.system.call<Execution, { session_id: number }>(
          "process/exec",
          {
            ...req,
            notify: true,
            escalated,
            approved,
            review_only: !!turn.options.reviewerFor,
            grants: extra ? [...turn.permissions, extra] : turn.permissions,
          },
          signal,
          ({ session_id }) => {
            registered = session_id;
            turn.state.processes.set(session_id, task);
            processLifecycle(turn.state).transition(
              task,
              "running",
              session_id,
            );
          },
        );
        return result;
      } finally {
        if (registered != null && registered !== result?.session_id) {
          turn.state.processes.delete(registered);
          // The system may have yielded just before cancellation arrived.
          if (!result)
            await turn.system
              .call("process/close", { session_id: registered })
              .catch(() => {});
          if (!result)
            processLifecycle(turn.state).transition(
              task,
              "cleaned",
              registered,
            );
        }
      }
    };
    let result = await run(escalated, prompt);
    if (
      turn.settings.approval === "on-failure" &&
      !escalated &&
      !full &&
      result.exit_code !== null &&
      result.exit_code !== 0 &&
      /permission denied|read-only file system|operation not permitted/i.test(
        result.output,
      ) &&
      (await ask(true))
    ) {
      result = await run(true, true);
    }
    if (result.session_id == null)
      processLifecycle(turn.state).transition(
        task,
        result.exit_code === 0 ? "completed" : "failed",
      );
    if (result.session_id != null && (extra || turn.grants.length))
      turn.scopedProcesses.add(result.session_id);
    return collect(turn, task, result, max);
  } catch (err) {
    const declined = err instanceof Error && err.message === denied;
    processLifecycle(turn.state).transition(
      task,
      declined ? "declined" : signal.aborted ? "cancelled" : "failed",
      undefined,
      err instanceof Error ? err.message : String(err),
    );
    commandEvent(turn, task, declined ? "declined" : "failed");
    throw err;
  }
}

export function shellTools(turn: Turn): Definition[] {
  return [
    {
      spec: shellSpec(turn),
      run: (raw, inv) => execute(turn, object(raw), inv.signal, inv.callId),
    },
    {
      spec: directSpec("write_stdin"),
      run: async (raw, inv) => {
        const input = object(raw);
        const id = integer(input.session_id, -1, 1);
        const pair = owned(turn.state, id);
        if (!pair) throw Error("unknown process session " + id);
        const [session_id, task] = pair;
        const chars = string(input.chars, "chars");
        const max = integer(
          input.max_output_tokens,
          Math.floor(
            turn.model.truncation_policy.limit /
              (turn.model.truncation_policy.mode === "bytes" ? 4 : 1),
          ),
          1,
          1000000,
        );
        const yield_time_ms = integer(input.yield_time_ms, 1000, 0, 3600000);
        const result = await turn.system.call<Execution>(
          "process/write",
          { session_id, chars, yield_time_ms },
          inv.signal,
        );
        if (result.session_id == null) {
          turn.state.processes.delete(session_id);
          processLifecycle(turn.state).transition(
            task,
            result.exit_code === 0 ? "completed" : "failed",
            session_id,
          );
        } else {
          processLifecycle(turn.state).transition(task, "running", session_id);
        }
        return collect(turn, task, result, max);
      },
    },
  ];
}
