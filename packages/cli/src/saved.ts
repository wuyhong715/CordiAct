// Port of tui/src/session_archive_commands.rs and cli/src/queue_cmd.rs
// from Codex rust-v0.180.0 (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { createInterface } from "node:readline/promises";
import {
  deleteSession,
  moveSession,
  queuedInput,
  savedSession,
  Submissions,
  type Settings,
  type System,
} from "@cordiact/agent";
import type { Args } from "./args.ts";
import { safe } from "./sanitize.ts";

export async function confirmDelete(
  id: string,
  name: string | undefined,
  force: boolean,
  signal: AbortSignal,
) {
  if (force) return true;
  if (!process.stdin.isTTY || !process.stderr.isTTY)
    throw Error("非交互删除需要 --force 和会话 UUID");
  const prompt = createInterface({
    input: process.stdin,
    output: process.stderr,
  });
  try {
    const answer = await prompt.question(
      "将永久删除会话 " +
        safe(name ? name + " (" + id + ")" : id) +
        "，此操作无法撤销。继续？[y/N] ",
      { signal },
    );
    return /^(y|yes)$/i.test(answer.trim());
  } finally {
    prompt.close();
  }
}
export async function savedCommand(
  args: Args,
  c: Settings,
  system: System,
  signal: AbortSignal,
) {
  const { v, command } = args;
  const target =
    command === "queue" ? v.thread! : v.last ? "last" : args.words[0]!;
  if (
    command === "delete" &&
    v.force &&
    !/^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/i.test(target)
  )
    throw Error("--force 需要会话 UUID，按名称删除须交互确认");
  let entry = await savedSession(c, target, command === "unarchive", !!v.last);
  if (!entry && command === "delete")
    entry = await savedSession(c, target, true, !!v.last);
  if (!entry) throw Error("找不到会话 " + target);
  const { name, id } = entry;
  if (command === "queue") {
    const queue = new Submissions(c.home);
    const row = queue.add(
      id,
      queuedInput(
        entry.cwd,
        [{ type: "text", text: v.message!, text_elements: [] }],
        { clientUserMessageId: randomUUIDv7() },
      ),
    );
    if (v.resume)
      process.stderr.write(
        "消息已保存。当前没有连接后台服务，恢复会话后可执行。\n",
      );
    return v.json
      ? { threadId: id, queuedSubmission: row }
      : "Queued message " + row.id + " for thread " + id + ".";
  }
  if (command === "delete") {
    if (!(await confirmDelete(id, name, !!v.force, signal)))
      return v.json ? { id, deleted: false } : "Delete cancelled.";
    await deleteSession(system, c, id);
    new Submissions(c.home).clear(id);
    if (v.json) return { id, deleted: true };
  } else {
    const archive = command === "archive";
    await moveSession(system, c, id, archive);
    if (v.json) return { id, archived: archive };
  }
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
