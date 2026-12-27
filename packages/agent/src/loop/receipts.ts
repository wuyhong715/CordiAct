// Port of OpenAI Codex rust-v0.180.0 state/src/runtime/thread_read_state.rs
// and app-server/src/request_processors/thread_read_state.rs (Apache-2.0).
import { randomUUID } from "node:crypto";
import { existsSync } from "node:fs";
import { join } from "node:path";
import type { DatabaseSync } from "node:sqlite";
import type { ThreadReadState } from "@codex-v2/ThreadReadState";
import type { Thread } from "@codex-v2/Thread";
import type { Turn } from "../turn.ts";
import { privateDatabase } from "./database.ts";

export function eligibleSource(source?: string | null) {
  return (
    source == null ||
    ["user", "agent_created_thread", "feature:agent_created_thread"].includes(
      source,
    )
  );
}
export function eligibleThread(thread: Thread) {
  return (
    !thread.ephemeral &&
    typeof thread.source === "string" &&
    thread.source !== "unknown" &&
    eligibleSource(thread.threadSource)
  );
}
function project(row: Record<string, unknown>): ThreadReadState {
  const first = row.first_unread_turn;
  return {
    firstUnread:
      typeof first === "string"
        ? first
          ? { type: "turn", turnId: first }
          : { type: "threadStart" }
        : null,
    revision: String(row.revision),
  };
}
const initial = (id: string): ThreadReadState => ({
  firstUnread: null,
  revision: "initial:" + id,
});
export class Receipts {
  readonly path: string;
  constructor(home: string) {
    this.path = join(home, "thread-read.sqlite");
  }
  #with<T>(write: boolean, fn: (db: DatabaseSync) => T) {
    const db = privateDatabase(this.path);
    try {
      db.exec(
        "CREATE TABLE IF NOT EXISTS thread_read_receipts(thread_id TEXT PRIMARY KEY, first_unread_turn TEXT, revision TEXT NOT NULL, last_published_turn TEXT)",
      );
      if (write) db.exec("BEGIN IMMEDIATE");
      const result = fn(db);
      if (write) db.exec("COMMIT");
      return result;
    } finally {
      db.close();
    }
  }
  list(ids: string[]) {
    const states: Record<string, ThreadReadState> = Object.fromEntries(
      ids.map((id) => [id, initial(id)]),
    );
    if (!ids.length || !existsSync(this.path)) return states;
    try {
      return this.#with(false, (db) => {
        for (let i = 0; i < ids.length; i += 998) {
          const chunk = ids.slice(i, i + 998);
          const query = db.prepare(
            "SELECT thread_id,first_unread_turn,revision FROM thread_read_receipts WHERE thread_id IN (" +
              chunk.map(() => "?").join(",") +
              ")",
          );
          for (const row of query.all(...chunk))
            states[String(row.thread_id)] = project(row);
        }
        return states;
      });
    } catch {
      return null;
    }
  }
  publish(id: string, turn: string) {
    return this.#with(true, (db) => {
      const row = db
        .prepare(
          `INSERT INTO thread_read_receipts(thread_id,first_unread_turn,revision,last_published_turn)
       VALUES (?,?,?,?) ON CONFLICT(thread_id) DO UPDATE SET
       first_unread_turn=COALESCE(thread_read_receipts.first_unread_turn,excluded.first_unread_turn),
       revision=excluded.revision,last_published_turn=excluded.last_published_turn
       WHERE thread_read_receipts.last_published_turn IS NOT excluded.last_published_turn
       RETURNING first_unread_turn,revision`,
        )
        .get(id, turn, randomUUID(), turn);
      if (row) return project(row);
    });
  }
  mark(id: string, expected: string, operation: "read" | "unread") {
    return this.#with(true, (db) => {
      const row = db
        .prepare(
          "SELECT first_unread_turn,revision FROM thread_read_receipts WHERE thread_id=?",
        )
        .get(id);
      const prior = row ? project(row) : initial(id);
      if (prior.revision !== expected)
        return { conflict: true, readState: prior };
      const result = db
        .prepare(
          `INSERT INTO thread_read_receipts(thread_id,first_unread_turn,revision)
     VALUES(?,?,?) ON CONFLICT(thread_id) DO UPDATE SET first_unread_turn=excluded.first_unread_turn,
     revision=excluded.revision RETURNING first_unread_turn,revision`,
        )
        .get(id, operation === "read" ? null : "", randomUUID())!;
      return { conflict: false, readState: project(result) };
    });
  }
  remove(id: string) {
    if (existsSync(this.path))
      this.#with(true, (db) =>
        db
          .prepare("DELETE FROM thread_read_receipts WHERE thread_id=?")
          .run(id),
      );
  }
}

// Called only after the turn has been written. A replay, child thread or
// background task must not move the user's unread cursor.
export function publish(turn: Turn, failed = false) {
  const { history, options, settings } = turn;
  if (
    !history.persisted ||
    options.parent ||
    options.ephemeral ||
    options.memoryFor ||
    options.structured ||
    options.side ||
    !eligibleSource(history.meta.thread_source) ||
    turn.state.path !== "/root"
  )
    return;
  if (
    !failed &&
    (!turn.last.trim() ||
      history.goal?.status === "active" ||
      turn.last.includes("<decision>DONT_NOTIFY</decision>"))
  )
    return;
  try {
    const state = new Receipts(settings.home).publish(history.id, turn.id);
    if (state) turn.ui.readState?.(state);
  } catch {
    // Receipt failure cannot undo an already persisted answer.
  }
}
