// Use the release's WebSocket transport for the same schema-checked
// Python Editor scenarios as stdio. Keep this independent of the port client.
import { createRequire } from "node:module";
import { createConnection } from "node:net";
import { realpathSync } from "node:fs";
import { createInterface } from "node:readline";
import { once } from "node:events";
const WebSocket = createRequire(
  new URL("../packages/cli/package.json", import.meta.url),
)("ws");
const path = realpathSync(process.argv[2]);
const ws = new WebSocket("ws://localhost/rpc", {
  createConnection: () => createConnection(path),
  perMessageDeflate: false,
});
ws.on("message", (data) => process.stdout.write(data + "\n"));
ws.on("close", () => process.stdin.destroy());
await once(ws, "open");
for await (const line of createInterface({ input: process.stdin })) {
  if (ws.readyState !== WebSocket.OPEN) break;
  ws.send(line);
}
ws.close();
