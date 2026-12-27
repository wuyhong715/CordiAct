// Port of Codex rust-v0.180.0 state/src/runtime/queued_items and
// app-server/src/request_processors/thread_queue_processor.rs (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { closeSync, constants, fstatSync, openSync, existsSync } from "node:fs";
import { join, resolve } from "node:path";
import { DatabaseSync } from "node:sqlite";
import type { QueuedSubmission } from "@codex-v2/QueuedSubmission";
import type { UserInput } from "@codex-v2/UserInput";
import { record, type Dict } from "../types.ts";

export type Submission = QueuedSubmission;

function metadata(raw: unknown) {
  if (raw == null) return null;
  if (!record(raw) || Object.values(raw).some((s) => typeof s !== "string"))
    throw Error("invalid responsesapiClientMetadata");
  const fields = Object.entries(raw);
  if (fields.length > 100 || JSON.stringify(raw).length > 64 * 1024)
    throw Error("client metadata is too large");
  return fields.length ? (raw as Record<string, string>) : null;
}
export function queuedInput(
  cwd: string,
  input: UserInput[],
  values: Dict,
  prior?: Submission,
): Submission {
  const user = prior?.clientUserMessageId ?? values.clientUserMessageId;
  if (typeof user !== "string" || !user.trim() || user.length > 512)
    throw Error("invalid clientUserMessageId");
  if (!input.length) throw Error("input must not be empty");
  return {
    id: prior?.id ?? randomUUIDv7(),
    clientUserMessageId: user,
    responsesapiClientMetadata:
      metadata(values.responsesapiClientMetadata) ??
      prior?.responsesapiClientMetadata ??
      null,
    input: input.map((item) =>
      item.type === "localImage" || item.type === "localAudio"
        ? { ...item, path: resolve(cwd, item.path) }
        : item,
    ),
  };
}

// All clients share this small, independent database. No queue operation
// needs to take the rollout writer lease, including queueing while a turn
// is streaming. No transaction may span an await or a plugin invocation.
export class Submissions {
  readonly path: string;
  constructor(home: string) {
    this.path = join(home, "thread-queue.sqlite");
  }
  #run<T>(
    thread: string,
    write: boolean,
    action: (rows: Submission[]) => T,
  ): T {
    if (!/^[0-9a-f-]{36}$/.test(thread)) throw Error("invalid thread id");
    if (!write && !existsSync(this.path)) return action([]);
    const fd = openSync(
      this.path,
      constants.O_RDWR |
        constants.O_NOFOLLOW |
        constants.O_CREAT |
        constants.O_NONBLOCK,
      0o600,
    );
    try {
      const file = fstatSync(fd);
      if (
        !file.isFile() ||
        file.nlink !== 1 ||
        file.uid !== process.getuid?.() ||
        (file.mode & 0o077) !== 0
      )
        throw Error("invalid queue database");
    } finally {
      closeSync(fd);
    }
    const db = new DatabaseSync(this.path, { timeout: 3000 });
    try {
      db.exec(
        "PRAGMA trusted_schema=OFF; PRAGMA secure_delete=ON; CREATE TABLE IF NOT EXISTS submissions (thread TEXT NOT NULL, id TEXT PRIMARY KEY, position INTEGER NOT NULL, body TEXT NOT NULL); CREATE INDEX IF NOT EXISTS submission_order ON submissions(thread,position)",
      );
      if (write) db.exec("BEGIN IMMEDIATE");
      const rows = db
        .prepare(
          "SELECT body FROM submissions WHERE thread=? ORDER BY position",
        )
        .all(thread)
        .map((r) => JSON.parse(r.body as string) as Submission);
      const result = action(rows);
      if (write) {
        if (rows.length > 100)
          throw Error("queue cannot contain more than 100 submissions");
        db.prepare("DELETE FROM submissions WHERE thread=?").run(thread);
        const add = db.prepare(
          "INSERT INTO submissions(thread,id,position,body) VALUES(?,?,?,?)",
        );
        for (const [i, r] of rows.entries())
          add.run(thread, r.id, i, JSON.stringify(r));
        db.exec("COMMIT");
      }
      return result;
    } finally {
      db.close();
    }
  }
  list(thread: string) {
    return this.#run(thread, false, (rows) => rows);
  }
  add(thread: string, item: Submission) {
    return this.#run(thread, true, (rows) => {
      rows.push(item);
      return item;
    });
  }
  update(
    thread: string,
    id: string,
    cwd: string,
    input: UserInput[],
    params: Dict,
  ) {
    return this.#run(thread, true, (rows) => {
      const index = rows.findIndex((r) => r.id === id);
      if (index < 0) throw Error("queued submission not found: " + id);
      return (rows[index] = queuedInput(cwd, input, params, rows[index]));
    });
  }
  reorder(thread: string, ids: string[]) {
    this.#run(thread, true, (rows) => {
      const index = new Map(rows.map((row) => [row.id, row]));
      if (
        index.size !== ids.length ||
        index.size !== new Set(ids).size ||
        ids.some((id) => !index.has(id))
      )
        throw Error("expected every queued submission exactly once");
      rows.splice(0, rows.length, ...ids.map((id) => index.get(id)!));
    });
  }
  remove(thread: string, id: string) {
    return this.#run(thread, true, (rows) => {
      const index = rows.findIndex((r) => r.id === id);
      return index < 0 ? false : !!rows.splice(index, 1).length;
    });
  }
  clear(thread: string) {
    if (existsSync(this.path))
      this.#run(thread, true, (rows) => {
        rows.length = 0;
      });
  }
}
