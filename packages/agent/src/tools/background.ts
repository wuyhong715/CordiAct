// Adapted from OpenAI Codex rust-v0.180.0 core/src/unified_exec/
// process_manager.rs (Apache-2.0). Only this thread's handles may be exposed.
import type { SessionState } from "../turn.ts";

export type ProcessLifecycleStatus =
  | "started"
  | "running"
  | "completed"
  | "failed"
  | "declined"
  | "cancelled"
  | "cleaned";

export interface ProcessLifecycleEvent {
  readonly processId: number;
  readonly sessionId?: number;
  readonly taskId: string;
  readonly sourceId: string;
  readonly command: string;
  readonly cwd: string;
  readonly status: ProcessLifecycleStatus;
  readonly error?: string;
  readonly at: number;
}

export type ProcessLifecycleListener = (event: ProcessLifecycleEvent) => void;

/** Typed, session-scoped lifecycle projection for terminal jobs. */
export class ProcessLifecycle {
  readonly #states = new Map<number, ProcessLifecycleEvent>();
  readonly #history: ProcessLifecycleEvent[] = [];
  readonly #listeners = new Set<ProcessLifecycleListener>();

  on(listener: ProcessLifecycleListener): () => void {
    if (typeof listener !== "function")
      throw Error("invalid process lifecycle listener");
    this.#listeners.add(listener);
    return () => this.#listeners.delete(listener);
  }

  transition(
    task: ShellTask,
    status: ProcessLifecycleStatus,
    sessionId?: number,
    error?: string,
  ): ProcessLifecycleEvent {
    const event: ProcessLifecycleEvent = {
      processId: task.processId,
      ...(sessionId === undefined ? {} : { sessionId }),
      taskId: task.id,
      sourceId: task.sourceId,
      command: task.command,
      cwd: task.cwd,
      status,
      ...(error ? { error } : {}),
      at: Date.now(),
    };
    this.#states.set(task.processId, event);
    this.#history.push(event);
    for (const listener of [...this.#listeners]) {
      try {
        listener(event);
      } catch {
        this.#listeners.delete(listener);
      }
    }
    return event;
  }

  state(processId: number) {
    return this.#states.get(processId)?.status;
  }

  snapshot() {
    return [...this.#history];
  }

  clear() {
    this.#states.clear();
    this.#history.length = 0;
    this.#listeners.clear();
  }
}

const lifecycles = new WeakMap<SessionState, ProcessLifecycle>();
export function processLifecycle(state: SessionState) {
  let lifecycle = lifecycles.get(state);
  if (!lifecycle) {
    lifecycle = new ProcessLifecycle();
    lifecycles.set(state, lifecycle);
    state.processLifecycle = lifecycle;
  }
  return lifecycle;
}

export interface ShellTask {
  id: string;
  processId: number;
  sourceId: string;
  command: string;
  raw: string;
  argv: string[];
  cwd: string;
  output: string;
}

// Allocate before approval so item/started, tool results, subsequent input
// and terminal management refer to the same process. The private transport
// also runs git helpers and reviewers. Never accept one of its IDs directly.
let nextId = 1;
export function processId() {
  if (nextId > 2147483647) throw Error("process ID space exhausted");
  return nextId++;
}
export function owned(state: SessionState, id: number) {
  for (const pair of state.processes) if (pair[1].processId === id) return pair;
}
export async function background(state: SessionState) {
  const snapshot = [...state.processes];
  if (!snapshot.length) return [];
  const entries =
    await state.system.call<{ id: number; active: boolean }[]>("process/list");
  const running = new Map(entries.map((row) => [row.id, row.active]));
  const active = [];
  for (const [id, task] of snapshot) {
    if (state.processes.get(id) !== task) continue;
    // Exited processes still have an unread final write_stdin response.
    // Only discard an entry if the host has already forgotten its handle.
    if (!running.has(id)) {
      processLifecycle(state).transition(task, "cleaned", id);
      state.processes.delete(id);
    }
    if (running.get(id))
      processLifecycle(state).transition(task, "running", id);
    if (running.get(id))
      active.push({
        itemId: task.sourceId,
        processId: String(task.processId),
        command: task.raw,
        cwd: task.cwd,
        osPid: null,
        cpuPercent: null,
        rssKb: null,
      });
  }
  return active.sort((a, b) => Number(a.processId) - Number(b.processId));
}
export async function terminate(state: SessionState, id: number) {
  const pair = owned(state, id);
  if (!pair) return false;
  const [session_id, task] = pair;
  const lifecycle = processLifecycle(state);
  lifecycle.transition(task, "cancelled", session_id);
  state.processes.delete(session_id);
  const closed = await state.system.call<boolean>("process/close", {
    session_id,
  });
  lifecycle.transition(task, "cleaned", session_id);
  return closed;
}
export async function clean(state: SessionState) {
  const items = [...state.processes.values()];
  await Promise.all(items.map((task) => terminate(state, task.processId)));
}
