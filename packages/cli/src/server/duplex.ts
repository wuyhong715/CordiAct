// The embedded command center and debug client use the same framed protocol.
import { PassThrough } from "node:stream";
import { aborted } from "@cordiact/agent";
import { MAX_FRAME, type Wire } from "./connection.ts";

export function pair(trace = false) {
  const requests = new PassThrough({ objectMode: true });
  const replies = new PassThrough({ objectMode: true });
  let closed = false;
  const close = () => {
    if (closed) return;
    closed = true;
    requests.end();
    replies.end();
  };
  const wire = (
    messages: PassThrough,
    output: PassThrough,
    prefix: string,
  ): Wire => ({
    messages,
    close,
    send(data) {
      if (closed) throw aborted();
      if (Buffer.byteLength(data) > MAX_FRAME)
        throw Error("app-server frame exceeds 64 MiB");
      if (trace) {
        const pretty = JSON.stringify(JSON.parse(data), null, 2);
        process.stdout.write(pretty.replace(/^/gm, prefix + " ") + "\n");
      }
      output.write(data);
    },
  });
  return [wire(replies, requests, ">"), wire(requests, replies, "<")] as const;
}
