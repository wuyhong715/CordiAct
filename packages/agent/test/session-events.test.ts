import { describe, expect, it } from "vitest";
import {
  SessionEventLog,
  SessionProjection,
  type ThreadEvent,
} from "../src/index.ts";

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
});
