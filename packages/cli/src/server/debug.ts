// Port of OpenAI Codex rust-v0.180.0 app-server-test-client/src/lib.rs.
// The trace is taken from the actual v2 transport, not synthesized from a
// model response. A private duplex stream avoids opening a listener.
import { PassThrough } from "node:stream";
import { assets, object, string, aborted, type Dict } from "@cordiact/agent";
import type { Args } from "../args.ts";
import { Client } from "./client.ts";
import { connected } from "./index.ts";
import { MAX_FRAME, type Wire } from "./connection.ts";

function pair() {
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
      const pretty = JSON.stringify(JSON.parse(data), null, 2);
      process.stdout.write(pretty.replace(/^/gm, prefix + " ") + "\n");
      output.write(data);
    },
  });
  return [wire(replies, requests, ">"), wire(requests, replies, "<")] as const;
}
const defaultFields = (fields: string) =>
  Object.fromEntries(fields.split(/\s+/).map((key) => [key, null]));

export async function sendMessage(
  args: Args,
  binary: string,
  signal: AbortSignal,
) {
  const [local, remote] = pair();
  const client = new Client(local, true);
  const stop = () => client.close();
  signal.throwIfAborted();
  signal.addEventListener("abort", stop, { once: true });
  const server = connected(args, binary, signal, remote).catch((error) =>
    client.close(error),
  );
  const result = Promise.withResolvers<Dict>();
  const line = (text: string) => process.stdout.write("< " + text + "\n");
  client.onMessage = (method, params) => {
    if (method === "turn/completed") result.resolve(object(params.turn));
    if (method === "turn/started") line(method + " notification: InProgress");
    if (method === "item/completed" || method === "item/started") {
      const item = object(params.item);
      line(method.replace("/", " ") + ": " + String(item.type));
    }
  };
  try {
    const init = await client.call("initialize", {
      clientInfo: {
        name: "cordiact-toy-app-server",
        title: "CordiAct Toy App Server",
        version: assets.version,
      },
      capabilities: {
        experimentalApi: true,
        requestAttestation: false,
        optOutNotificationMethods: [
          "command/exec/outputDelta",
          "item/agentMessage/delta",
          "item/plan/delta",
          "item/fileChange/outputDelta",
          "item/reasoning/summaryTextDelta",
          "item/reasoning/textDelta",
        ],
      },
    });
    client.send({ method: "initialized" });
    line("initialize response: " + JSON.stringify(init));
    const session = await client.call(
      "thread/start",
      defaultFields(
        "useSearchMcp model modelProvider cwd runtimeWorkspaceRoots approvalPolicy approvalsReviewer sandbox permissions config serviceName baseInstructions developerInstructions personality multiAgentMode ephemeral historyMode sessionStartSource threadSource projectId daybreakEnabled daybreakProgramPropagationEnrolled environments dynamicTools selectedCapabilityRoots mockExperimentalField",
      ),
    );
    const threadId = string(object(session.thread).id);
    line("thread/start response: " + threadId);
    const start = await client.call("turn/start", {
      threadId,
      disabledPluginIds: null,
      clientUserMessageId: null,
      input: [{ type: "text", text: args.words.at(-1), text_elements: [] }],
      ...defaultFields(
        "turnTrigger parentTurnId rootTurnId toolOutput responsesapiClientMetadata responsesapiClientMetadataPatch additionalContext environments cwd runtimeWorkspaceRoots approvalPolicy approvalsReviewer sandboxPolicy permissions model serviceTierForTurn effort summary personality outputSchema collaborationMode multiAgentMode cyberAccessProgram",
      ),
    });
    const id = string(object(start.turn).id);
    line("turn/start response: " + id);
    const finished = await Promise.race([result.promise, client.disconnected]);
    if (finished instanceof Error) throw finished;
    if (finished.id !== id) throw Error("turn id changed");
    const status = string(finished.status);
    line(
      "turn/completed notification: " +
        status.charAt(0).toUpperCase() +
        status.slice(1),
    );
    if (status !== "completed") process.exitCode = 1;
  } finally {
    signal.removeEventListener("abort", stop);
    client.close();
    await server;
  }
}
