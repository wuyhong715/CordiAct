import { describe, expect, it } from "vitest";
import {
  ProcessLifecycle,
  processLifecycle,
  terminate,
  type ShellTask,
} from "../src/tools/background.ts";
import type { SessionState } from "../src/turn.ts";

const task: ShellTask = {
  id: "item-1",
  processId: 41,
  sourceId: "turn-1",
  command: "echo ok",
  raw: "echo ok",
  argv: ["/bin/sh", "-lc", "echo ok"],
  cwd: "/workspace",
  output: "",
};

describe("process lifecycle", () => {
  it("projects a normal terminal job lifecycle with typed events", () => {
    const lifecycle = new ProcessLifecycle();
    const events: string[] = [];
    lifecycle.on((event) => events.push(event.status));

    lifecycle.transition(task, "started");
    lifecycle.transition(task, "running", 9001);
    lifecycle.transition(task, "completed", 9001);

    expect(events).toEqual(["started", "running", "completed"]);
    expect(lifecycle.state(task.processId)).toBe("completed");
    expect(lifecycle.snapshot()[1]).toMatchObject({
      processId: 41,
      sessionId: 9001,
      status: "running",
    });
    expect(lifecycle.snapshot()[2]).toMatchObject({
      sessionId: 9001,
      status: "completed",
    });
  });

  it("records cancellation and errors, then supports cleanup", () => {
    const lifecycle = new ProcessLifecycle();
    const seen: string[] = [];
    lifecycle.on((event) => seen.push(event.status));

    lifecycle.transition(task, "started");
    lifecycle.transition(task, "cancelled", 9001);
    lifecycle.transition(task, "failed", 9001, "permission denied");
    lifecycle.transition(task, "declined", 9001, "approval denied");

    expect(lifecycle.state(task.processId)).toBe("declined");
    expect(lifecycle.snapshot().at(-1)).toMatchObject({
      status: "declined",
      error: "approval denied",
    });
    expect(seen).toEqual(["started", "cancelled", "failed", "declined"]);

    lifecycle.clear();
    expect(lifecycle.snapshot()).toEqual([]);
    expect(lifecycle.state(task.processId)).toBeUndefined();
  });

  it("disposes listeners and does not let a bad observer break transitions", () => {
    const lifecycle = new ProcessLifecycle();
    const seen: string[] = [];
    lifecycle.on(() => {
      throw Error("observer failed");
    });
    const remove = lifecycle.on((event) => seen.push(event.status));
    lifecycle.transition(task, "started");
    remove();
    lifecycle.transition(task, "cleaned");
    expect(seen).toEqual(["started"]);
  });

  it("marks an owned session cancelled and cleaned during termination", async () => {
    const calls: string[] = [];
    const state = {
      processes: new Map([[9001, task]]),
      system: {
        async call(method: string) {
          calls.push(method);
          return true;
        },
      },
    } as unknown as SessionState;
    const lifecycle = processLifecycle(state);
    const seen: string[] = [];
    lifecycle.on((event) => seen.push(event.status));

    await expect(terminate(state, 41)).resolves.toBe(true);
    expect(calls).toEqual(["process/close"]);
    expect(state.processes.size).toBe(0);
    expect(seen).toEqual(["cancelled", "cleaned"]);
  });
});
