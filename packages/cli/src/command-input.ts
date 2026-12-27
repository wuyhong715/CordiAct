import type { Readable } from "node:stream";

// A Node pipe may emit end immediately after the final data event even if
// pause() was called. Rust spawns control requests independently. Queue EOF
// behind the acknowledgement for the last write so it cannot close stdin first.
export function forwardInput(
  input: Readable,
  send: (data: Buffer, close: boolean) => Promise<unknown>,
) {
  let stopped = false,
    ended = false;
  let pending = Promise.resolve();
  const queue = (data: Buffer, close: boolean) => {
    input.pause();
    if (stopped || ended) return;
    ended = close;
    pending = pending.then(async () => {
      if (stopped) return;
      try {
        await send(data, close);
        if (!stopped && !ended) input.resume();
      } catch {
        // The command may exit before it consumes the rest of the pipe.
        stop();
      }
    });
  };
  const chunk = (data: Buffer) => queue(data, false);
  const end = () => queue(Buffer.alloc(0), true);
  function stop() {
    stopped = true;
    input.off("data", chunk).off("end", end).pause();
  }
  if (input.readableEnded) end();
  else input.once("end", end).on("data", chunk).resume();
  return stop;
}
