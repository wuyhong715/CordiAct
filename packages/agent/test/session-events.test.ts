import { describe, expect, it } from "vitest";
import {
  appendPersistedEvent,
  JsonlSessionEventStore,
  SessionEventLog,
  SessionProjection,
  restoreSessionEventLog,
  type ThreadEvent,
} from "../src/index.ts";
import { mkdtemp, writeFile, rm } from "node:fs/promises";
import { join } from "node:path";

describe("session event log", () => {
  it("appends stable records and replays defensive copies", () => {
    const log = new SessionEventLog<ThreadEvent>();
    const first = log.append({ type: "thread.started", thread_id: "t1" }, 10);
    const second = log.append({ type: "turn.started" }, 20);
    expect(first.sequence).toBe(1);
    expect(second.sequence).toBe(2);
    expect(log.records().map((record) => record.sequence)).toEqual([1, 2]);
    const seen: string[] = [];
    log.replay((record) => seen.push(record.event.type));
    expect(seen).toEqual(["thread.started", "turn.started"]);
    expect(log.records()).not.toBe(log.records());
  });

  it("rebuilds a projection from the append-only records", () => {
    const log = new SessionEventLog<ThreadEvent>();
    log.append({ type: "thread.started", thread_id: "t1" }, 10);
    log.append({ type: "turn.started" }, 20);
    log.append(
      {
        type: "turn.completed",
        usage: {
          input_tokens: 4,
          cached_input_tokens: 0,
          cache_write_input_tokens: 0,
          output_tokens: 3,
          reasoning_output_tokens: 1,
        },
      },
      30,
    );
    const reducer = (
      state: { turns: number },
      record: { event: ThreadEvent },
    ) => ({
      turns: state.turns + Number(record.event.type === "turn.completed"),
    });
    const projection = log.project({ turns: 0 }, reducer);
    expect(projection.snapshot()).toEqual({ turns: 1 });
    expect(projection.sequence).toBe(3);
    expect(
      new SessionProjection({ turns: 0 }, reducer, log.records()).snapshot(),
    ).toEqual({ turns: 1 });
  });

  it("rejects gaps and preserves the legacy ThreadEvent shape", () => {
    const log = new SessionEventLog<ThreadEvent>();
    expect(() =>
      log.appendRecord({
        sequence: 2,
        timestamp: 1,
        event: { type: "turn.started" },
      }),
    ).toThrow("contiguous");
    log.append({ type: "error", message: "legacy event" }, 1);
    expect(log.records()[0]?.event).toEqual({
      type: "error",
      message: "legacy event",
    });
  });

  it("persists and restores through the optional JSONL provider", async () => {
    const dir = await mkdtemp("/tmp/cordiact-events-");
    try {
      const store = new JsonlSessionEventStore<ThreadEvent>(
        join(dir, "events.jsonl"),
      );
      const log = new SessionEventLog<ThreadEvent>();
      await appendPersistedEvent(log, store, { type: "turn.started" }, 10);
      await appendPersistedEvent(
        log,
        store,
        { type: "error", message: "stored" },
        20,
      );
      const restored = await restoreSessionEventLog(store);
      expect(restored.records()).toEqual(log.records());
      expect(
        restored
          .project({ errors: 0 }, (state, record) => ({
            errors: state.errors + Number(record.event.type === "error"),
          }))
          .snapshot(),
      ).toEqual({ errors: 1 });
    } finally {
      await rm(dir, { recursive: true, force: true });
    }
  });

  it("fails clearly on malformed or non-contiguous JSONL", async () => {
    const dir = await mkdtemp("/tmp/cordiact-events-");
    try {
      const path = join(dir, "broken.jsonl");
      await writeFile(
        path,
        '{"sequence":2,"timestamp":1,"event":{"type":"turn.started"}}\n',
      );
      await expect(
        new JsonlSessionEventStore<ThreadEvent>(path).read(),
      ).rejects.toThrow("sequence");
      await writeFile(path, "not-json\n");
      await expect(
        new JsonlSessionEventStore<ThreadEvent>(path).read(),
      ).rejects.toThrow("JSON");
    } finally {
      await rm(dir, { recursive: true, force: true });
    }
  });
});
