// Port of Codex rust-v0.180.0 app-server/src/request_processors/turn_processor.rs.
import { isAbsolute } from "node:path";
import { InvalidPlan, string, type Agent, type Dict } from "@cordiact/agent";
import { RpcError, validateInputText } from "./connection.ts";

export async function prepareApprovedPlan(agent: Agent, p: Dict) {
  const markdown = string(p.markdown, "markdown");
  validateInputText([markdown]);
  const path = p.attachmentPath == null ? undefined : string(p.attachmentPath);
  if (path !== undefined && !isAbsolute(path))
    throw new RpcError(
      -32602,
      "`attachmentPath` must be absolute on the app server",
    );
  try {
    return await agent.preparePlan(markdown, path);
  } catch (e) {
    if (e instanceof InvalidPlan) throw new RpcError(-32600, e.message);
    throw e;
  }
}
