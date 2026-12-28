import { describe, expect, it } from "vitest";
import { EventBus } from "../src/event-bus.ts";
import { Plugins } from "../src/plugins.ts";

type Events = { value: number; text: string };

describe("typed event bus", () => {
  it("emits and unsubscribes typed observers", () => {
    const bus = new EventBus<Events>();
    const values: number[] = [];
    const remove = bus.on("value", (value) => values.push(value));
    bus.emit("value", 1);
    remove();
    bus.emit("value", 2);
    expect(values).toEqual([1]);
  });

  it("runs serial and parallel listeners", async () => {
    const bus = new EventBus<Events>();
    const order: string[] = [];
    bus.on("text", async (value) => {
      order.push("a:" + value);
      await Promise.resolve();
      order.push("a:done");
    });
    bus.on("text", (value) => order.push("b:" + value));
    await bus.serial("text", "x");
    expect(order).toEqual(["a:x", "a:done", "b:x"]);
    order.length = 0;
    await bus.parallel("text", "y");
    expect(order).toContain("a:y");
    expect(order).toContain("b:y");
  });

  it("supports waterfall and bail semantics", async () => {
    const bus = new EventBus<Events>();
    bus.on("value", (value) => value + 1);
    bus.on("value", (value) => value * 2);
    expect(await bus.waterfall("value", 2)).toBe(6);
    bus.on("text", (value) => (value === "match" ? "handled" : undefined));
    bus.on("text", () => "fallback");
    expect(await bus.bail<string>("text", "match")).toBe("handled");
  });

  it("bridges legacy thread events into the typed plugin bus", () => {
    const plugins = new Plugins();
    const seen: string[] = [];
    plugins.events.on("turn", (event) => seen.push(event.type));
    plugins.emit({ type: "thread.started", thread_id: "thread-1" });
    expect(seen).toEqual(["thread.started"]);
  });
});
