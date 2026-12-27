// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/app-server-protocol/
// src/protocol/v2/{turn,thread}.rs and app-server/src/request_processors.
// This host serves one local execution directory. Never reinterpret an
// unknown or remote environment as the local process's working directory.
import { realpath } from "node:fs/promises";
import { isAbsolute } from "node:path";
import { record, type Dict } from "@cordiact/agent";
import { RpcError } from "./connection.ts";

export interface Selection {
  disabled: boolean;
  roots: string[];
}
const bad = (message: string): never => {
  throw new RpcError(-32600, message);
};

export async function selection(
  p: Dict,
  root: string,
): Promise<Selection | undefined> {
  if (p.environments == null) {
    if (p.runtimeWorkspaceRoots != null)
      return { disabled: false, roots: p.runtimeWorkspaceRoots as string[] };
    return;
  }
  const envs = p.environments;
  if (!Array.isArray(envs)) return bad("expected environments array");
  if (!envs.length) return { disabled: true, roots: [] };
  if (envs.length > 1) return bad("only one local environment is supported");
  const local = envs[0];
  if (!record(local) || local.environmentId !== "local")
    return bad("unknown turn environment id");
  if (
    typeof local.cwd !== "string" ||
    !isAbsolute(local.cwd) ||
    (await realpath(local.cwd).catch(() => null)) !== root
  )
    return bad("the local environment cwd must match the thread directory");
  const roots = local.runtimeWorkspaceRoots ?? [root];
  if (
    !Array.isArray(roots) ||
    roots.some((r) => typeof r !== "string" || !isAbsolute(r))
  )
    return bad("invalid environment workspace roots");
  return { disabled: false, roots };
}
