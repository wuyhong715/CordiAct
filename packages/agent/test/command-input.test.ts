import { PassThrough } from "node:stream";
import { setImmediate } from "node:timers/promises";
import { describe, expect, it } from "vitest";
import { forwardInput } from "../../cli/src/command-input.ts";

describe("sandbox stdin", () => {
  it("waits for the last write even when end and data arrive together", async () => {
    const input = new PassThrough();
    const write = Promise.withResolvers<void>();
    const events: string[] = [];
    const detach = forwardInput(input, async (bytes, close) => {
      events.push(close ? "end" : bytes.toString());
      if (!close) await write.promise;
    });
    input.emit("data", Buffer.from("hello\n"));
    input.emit("end");
    await setImmediate();
    expect(events).toEqual(["hello\n"]);
    write.resolve();
    await setImmediate();
    expect(events).toEqual(["hello\n", "end"]);
    detach();
    expect(input.listenerCount("data")).toBe(0);
  });
  it("stops after early process exit without resuming a detached pipe", async () => {
    const input = new PassThrough();
    const write = Promise.withResolvers<void>();
    const detach = forwardInput(input, () => write.promise);
    input.write("hello");
    await setImmediate();
    detach();
    write.resolve();
    await setImmediate();
    expect(input.isPaused()).toBe(true);
    expect(input.listenerCount("end")).toBe(0);
  });
  it("closes an already consumed stream once", async () => {
    const input = new PassThrough();
    input.resume();
    input.end();
    await setImmediate();
    const events: boolean[] = [];
    const stop = forwardInput(input, async (_, close) => events.push(close));
    await setImmediate();
    expect(events).toEqual([true]);
    stop();
  });
});
