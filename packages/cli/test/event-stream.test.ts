import { describe, expect, it } from "vitest";
import { ThreadEventStream } from "../src/server/event-stream.ts";

function endpoint() {
  const sent: { method: string; params: unknown }[] = [];
  return {
    sent,
    experimental: true,
    notify(method: string, params: unknown) {
      sent.push({ method, params });
    },
    request: async () => ({}),
  };
}

describe("app-server thread event stream", () => {
  it("keeps a monotonic bounded journal without changing wire notifications", () => {
    const target = endpoint();
    const stream = new ThreadEventStream(target, 2);
    stream.notify("turn/started", { threadId: "t" });
    stream.notify("serverRequest/resolved", { requestId: "r" });
    stream.notify("item/started", { itemId: "i" });
    stream.notify("item/completed", { itemId: "i" });

    expect(target.sent).toHaveLength(4);
    expect(stream.sequence).toBe(3);
    expect(stream.records().map((event) => event.sequence)).toEqual([2, 3]);
    expect(stream.records().map((event) => event.method)).toEqual([
      "item/started",
      "item/completed",
    ]);
  });

  it("reports a reset when a cursor falls behind the retained window", () => {
    const stream = new ThreadEventStream(endpoint(), 2);
    stream.notify("one", {});
    stream.notify("two", {});
    stream.notify("three", {});
    expect(stream.page(0, 10)).toMatchObject({
      cursor: 0,
      reset: true,
      nextCursor: null,
      events: [
        { sequence: 2, method: "two" },
        { sequence: 3, method: "three" },
      ],
    });
    expect(stream.page(2, 1)).toMatchObject({
      cursor: 2,
      reset: false,
      nextCursor: null,
      events: [{ sequence: 3, method: "three" }],
    });
    expect(stream.page(99, 1)).toMatchObject({ cursor: 99, reset: true });
    expect(() => stream.page(0, 0)).toThrow(
      "invalid event stream cursor or limit",
    );
  });
});
