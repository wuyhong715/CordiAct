// OpenAI Codex rust-v0.180.0 exec/src/remote.rs and cli/src/queue_cmd.rs
// adapted for the CordiAct TypeScript client (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import type { Thread } from "@codex-v2/Thread";
import type { ThreadStartResponse } from "@codex-v2/ThreadStartResponse";
import { object, string, aborted, errorText, type Dict } from "@cordiact/agent";
import type { Args } from "./args.ts";
import { readPrompt } from "./prompt-input.ts";
import { confirmDelete } from "./saved.ts";
import { safe } from "./sanitize.ts";
import type { Terminal } from "./terminal.ts";
import { Client } from "./server/client.ts";
import { RemoteTurn } from "./remote-events.ts";

const uuid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
const text = (value: string) => [
  { type: "text", text: value, text_elements: [] },
];

function remoteSettings(args: Args) {
  const { v } = args;
  if (!["chat", "resume"].includes(args.command))
    throw Error("--remote supports exec and exec resume");
  if (
    v.trust ||
    v["ignore-user-config"] ||
    v["ignore-rules"] ||
    v["strict-config"] ||
    v.ephemeral ||
    v["thread-source"] ||
    v["cyber-access-program"] ||
    v["output-schema"] ||
    v.image ||
    v.oss ||
    v["local-provider"] ||
    v.profile ||
    v.sandbox ||
    v["approve-for-me"] ||
    v["dangerously-bypass-approvals-and-sandbox"] ||
    v["dangerously-bypass-hook-trust"] ||
    v.cd ||
    v.worktree ||
    v["add-dir"] ||
    v.provider ||
    v.plugin ||
    v["max-steps"] ||
    v["ask-for-approval"] ||
    v["permission-profile"] ||
    v["full-auto"]
  )
    throw Error(
      "--remote supports prompt, resume by UUID, model, reasoning effort, and output options; configure other agent settings on the server",
    );
  if (
    args.command === "resume" &&
    (!args.resume || !uuid.test(args.resume.id) || v.last || v.all)
  )
    throw Error("remote resume requires a thread UUID");
  let model: string | undefined, effort: string | undefined;
  for (const raw of args.init.overrides) {
    const key = raw.split("=", 1)[0]!.trim();
    if (!raw.includes("=")) throw Error("invalid config override " + key);
    if (key !== "model" && key !== "model_reasoning_effort")
      throw Error(
        "--remote does not support config override " +
          key +
          "; configure it on the server",
      );
    const part = raw.slice(raw.indexOf("=") + 1).trim();
    let value = part;
    if (part.startsWith('"')) value = string(JSON.parse(part));
    else if (/^'.*'$/.test(part)) value = part.slice(1, -1);
    else if (/^(?:true|false|[-+]?\d+(?:\.\d+)?)$|^[\[{]/.test(part))
      throw Error("invalid " + key + " override: expected a string");
    if (key === "model") model = value;
    else effort = value;
  }
  return { model: v.model ?? model, effort };
}

export async function runRemoteTurn(
  client: Client,
  terminal: Terminal,
  threadId: string,
  params: Dict,
  signal: AbortSignal,
  options?: {
    method?: "review/start" | "thread/compact/start" | "thread/shellCommand";
    attach?: string;
    early?: [string, Dict][];
    ready?: (id: string) => void;
  },
) {
  // The response and first notification can occupy the same socket read.
  // Do not attach a turn to another client's submission on this thread.
  let turn: RemoteTurn | undefined;
  const early: [string, Dict][] = options?.early ?? [];
  const announced = Promise.withResolvers<string>();
  const previous = client.onMessage;
  client.onMessage = (method, p) => {
    previous(method, p);
    if (method === "turn/started" && p.threadId === threadId && p.turn)
      announced.resolve(string(object(p.turn).id));
    if (turn) turn.handle(method, p);
    else if (early.length < 4096) early.push([method, p]);
    else throw Error("too many notifications before turn/start");
  };
  const interrupt = () => {
    if (turn)
      void client
        .call("turn/interrupt", { threadId, turnId: turn.id }, 3000)
        .catch(() => client.close());
  };
  let timeout: NodeJS.Timeout | undefined;
  let announcementTimeout: NodeJS.Timeout | undefined;
  const stop = () => {
    interrupt();
    timeout = setTimeout(() => client.close(aborted()), 4000);
  };
  signal.addEventListener("abort", stop, { once: true });
  let onDisconnect: (() => void) | undefined;
  try {
    signal.throwIfAborted();
    const response = options?.attach
      ? undefined
      : await client.call(options?.method ?? "turn/start", {
          ...params,
          threadId,
        });
    // Detach this turn's waiter when it finishes. Long-lived terminal
    // sessions must not keep every closed turn until the socket closes.
    client.closed.throwIfAborted();
    const disconnected = new Promise<never>((_, reject) => {
      onDisconnect = () => reject(client.closed.reason);
      client.closed.addEventListener("abort", onDisconnect, { once: true });
    });
    const id =
      options?.attach ??
      (response?.turn
        ? string(object(response.turn).id)
        : await Promise.race([
            announced.promise,
            disconnected,
            new Promise<never>((_, reject) => {
              announcementTimeout = setTimeout(
                () => reject(Error("turn/started timed out")),
                15000,
              );
            }),
          ]));
    turn = new RemoteTurn(
      threadId,
      id,
      (e) => terminal.event(e),
      options ? terminal : undefined,
    );
    options?.ready?.(id);
    if (options?.attach) turn.handle("turn/started", { turn: { id } });
    if (signal.aborted) interrupt();
    const done = Promise.race([turn.completion.promise, disconnected]);
    for (const [method, p] of early) turn.handle(method, p);
    early.length = 0;
    return await done;
  } finally {
    signal.removeEventListener("abort", stop);
    clearTimeout(timeout);
    clearTimeout(announcementTimeout);
    if (onDisconnect) client.closed.removeEventListener("abort", onDisconnect);
    client.onMessage = previous;
  }
}

async function savedId(client: Client, args: Args) {
  const { command, v } = args;
  const target = command === "queue" ? v.thread! : args.words[0]!;
  if (!v.last && uuid.test(target)) return { id: target, name: undefined };
  if (command === "delete" && v.force)
    throw Error("--force 需要会话 UUID，按名称删除须交互确认");
  for (const archived of command === "delete"
    ? [false, true]
    : [command === "unarchive"]) {
    const seen = new Set<string>();
    let cursor: string | undefined;
    do {
      const page: { data: Thread[]; nextCursor?: string } = await client.call(
        "thread/list",
        {
          cursor,
          limit: 100,
          archived,
          modelProviders: [],
          sourceKinds: ["cli", "vscode", "appServer", "exec"],
          sortKey: "updated_at",
        },
      );
      const match = page.data.find((t) => v.last || t.name === target);
      if (match) return { id: match.id, name: match.name ?? undefined };
      cursor = page.nextCursor;
      if (cursor && seen.has(cursor))
        throw Error("repeated thread/list cursor");
      if (cursor) seen.add(cursor);
    } while (cursor);
  }
  throw Error("找不到会话 " + (target ?? ""));
}

export async function resumeQueued(client: Client, threadId: string) {
  try {
    const { thread } = await client.call<{ thread: Thread }>("thread/read", {
      threadId,
      includeTurns: false,
    });
    if (thread.status.type === "notLoaded")
      await client.call("thread/resume", { threadId, excludeTurns: true });
  } catch (e) {
    process.stderr.write(
      "消息已保存，恢复会话失败。" + safe(errorText(e)) + "\n",
    );
  }
}

async function remoteSaved(client: Client, args: Args, signal: AbortSignal) {
  const { id, name } = await savedId(client, args);
  const { command, v } = args;
  if (command === "queue") {
    const response = await client.call("thread/queue/add", {
      threadId: id,
      input: text(v.message!),
      clientUserMessageId: randomUUIDv7(),
    });
    if (v.resume) await resumeQueued(client, id);
    return v.json
      ? { threadId: id, ...response }
      : "Queued message " +
          string(object(response.queuedSubmission).id) +
          " for thread " +
          id +
          ".";
  }
  if (
    command === "delete" &&
    !(await confirmDelete(id, name, !!v.force, signal))
  )
    return v.json ? { id, deleted: false } : "Delete cancelled.";
  await client.call("thread/" + command, {
    threadId: id,
    ...(command === "delete" ? { savedSideChatIds: [] } : {}),
  });
  if (v.json)
    return command === "delete"
      ? { id, deleted: true }
      : { id, archived: command === "archive" };
  const action =
    command === "archive"
      ? "Archived"
      : command === "delete"
        ? "Deleted"
        : "Unarchived";
  return (
    action + " session " + (name ? safe(name) + " (" + id + ")" : id) + "."
  );
}

export async function remote(
  args: Args,
  terminal: Terminal,
  signal: AbortSignal,
  print: (s: unknown) => void,
  last: (file: string, result: string) => Promise<void>,
) {
  const { v } = args;
  const saved = ["queue", "archive", "unarchive", "delete"].includes(
    args.command,
  );
  const settings: { model?: string; effort?: string } = saved
    ? {}
    : remoteSettings(args);
  const prompt = saved ? "" : await readPrompt(args);
  const connecting = new AbortController();
  const stop = () => connecting.abort();
  signal.addEventListener("abort", stop, { once: true });
  let client: Client | undefined;
  try {
    signal.throwIfAborted();
    client = await Client.open(
      v.remote!,
      connecting.signal,
      v["remote-auth-token-env"],
    );
    if (saved) return print(await remoteSaved(client, args, signal));
    const { thread, approvalPolicy, approvalsReviewer } =
      await client.call<ThreadStartResponse>(
        args.resume ? "thread/resume" : "thread/start",
        args.resume
          ? { threadId: args.resume.id, excludeTurns: true }
          : { model: settings.model },
      );
    if (thread.status.type === "active")
      throw Error("remote thread already has an active turn");
    terminal.event({ type: "thread.started", thread_id: thread.id });
    if (approvalPolicy !== "never" && approvalsReviewer === "user")
      terminal.notice(
        "远程线程需要人工审批，exec 非交互模式会拒绝收到的审批请求。",
      );
    signal.removeEventListener("abort", stop);
    const answer = await runRemoteTurn(
      client,
      terminal,
      thread.id,
      { ...settings, input: text(prompt), turnTrigger: "exec" },
      signal,
    );
    if (!v.json) print(process.stdout.isTTY ? safe(answer) : answer);
    if (v["output-last-message"]) await last(v["output-last-message"], answer);
  } finally {
    signal.removeEventListener("abort", stop);
    client?.close();
  }
}
