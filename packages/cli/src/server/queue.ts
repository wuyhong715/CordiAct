// Codex rust-v0.180.0 app-server/src/request_processors/thread_queue_processor.rs.
import {
  Submissions,
  queuedInput,
  string,
  errorText,
  type Dict,
} from "@cordiact/agent";
import { answer, type Connection, RpcError } from "./connection.ts";
import { inputItems, type Session } from "./session.ts";
import { page } from "./protocol.ts";

export class Queue {
  readonly storage: Submissions;
  readonly rpc: Connection;
  readonly live: Map<string, Session>;
  readonly #pending: Set<string>;
  constructor(
    home: string,
    rpc: Connection,
    sessions: Map<string, Session>,
    pending = new Set<string>(),
  ) {
    this.#pending = pending;
    this.storage = new Submissions(home);
    this.rpc = rpc;
    this.live = sessions;
  }
  #notice(threadId: string) {
    const rpc = this.live.get(threadId)?.ui.rpc;
    if (rpc?.experimental) rpc.notify("thread/queue/changed", { threadId });
  }
  bind(session: Session) {
    if (session.ephemeral) return;
    session.drain = () => this.dispatch(session);
  }
  dispatch(s: Session) {
    if (
      s.ui.active ||
      s.ephemeral ||
      this.live.get(s.id) !== s ||
      this.#pending.has(s.id)
    )
      return;
    void this.#start(s)
      .then((r) => r?.after?.())
      .catch((e) => s.ui.notice(errorText(e)));
  }
  async #start(s: Session, explicit = false, which?: string) {
    if (this.#pending.has(s.id) || s.ui.active)
      throw Error("thread already has an active or pending turn");
    const row = this.storage
      .list(s.id)
      .find((r) => which == null || r.id === which);
    if (!row) {
      if (explicit) throw Error("queued submission not found");
      return;
    }
    this.#pending.add(s.id);
    try {
      const response = await s.start(row, () => {
        if (this.live.get(s.id) !== s || !this.storage.remove(s.id, row.id))
          throw Error("queued submission was removed");
      });
      return answer(response.result, () => {
        this.#notice(s.id);
        response.after?.();
      });
    } finally {
      this.#pending.delete(s.id);
    }
  }
  async handle(
    method: string,
    p: Dict,
    find: (id: string) => Promise<{ cwd: string }>,
  ) {
    if (!this.rpc.experimental)
      throw new RpcError(
        -32600,
        method + " requires experimentalApi capability",
      );
    const id = string(p.threadId);
    const s = this.live.get(id);
    try {
      if (s?.ephemeral)
        throw Error("ephemeral thread does not support queued submissions");
      const cwd = s?.agent.state.settings.root ?? (await find(id)).cwd;
      const db = this.storage;
      const changed = () => this.#notice(id);
      if (this.#pending.has(id) && method !== "thread/queue/list")
        throw Error("thread already has a pending turn");
      switch (method) {
        case "thread/queue/list":
          return answer(
            page(db.list(id), { ...p, limit: p.limit === 0 ? 1 : p.limit }),
          );
        case "thread/queue/add": {
          const item = queuedInput(cwd, inputItems(p.input), p);
          if (s && !s.ui.active) await s.agent.state.history.flush();
          const queuedSubmission = db.add(id, item);
          return answer({ queuedSubmission }, () => {
            changed();
            if (s) this.dispatch(s);
          });
        }
        case "thread/queue/update": {
          const queuedSubmission = db.update(
            id,
            string(p.queuedSubmissionId),
            cwd,
            inputItems(p.input),
            p,
          );
          return answer({ queuedSubmission }, changed);
        }
        case "thread/queue/delete": {
          const deleted = db.remove(id, string(p.queuedSubmissionId));
          return answer({ deleted }, deleted ? changed : undefined);
        }
        case "thread/queue/reorder": {
          if (!Array.isArray(p.queuedSubmissionIds))
            throw Error("expected submission ids");
          db.reorder(
            id,
            p.queuedSubmissionIds.map((i) => string(i)),
          );
          return answer({}, changed);
        }
        case "thread/queue/start": {
          if (!s)
            throw Error("resume the thread before starting a queued message");
          return (await this.#start(
            s,
            true,
            p.queuedSubmissionId == null
              ? undefined
              : string(p.queuedSubmissionId),
          ))!;
        }
        default:
          throw new RpcError(-32601, "unknown queue method");
      }
    } catch (e) {
      if (e instanceof RpcError) throw e;
      throw new RpcError(-32600, errorText(e));
    }
  }
}
