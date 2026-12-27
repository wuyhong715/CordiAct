// OpenAI Codex rust-v0.180.0 core/src/tools/handlers/request_permissions.rs
// and permission_preapproval.rs adapted to TS (Apache-2.0).
import { homedir } from "node:os";
import { resolve } from "node:path";
import { assets, directSpec } from "../assets.ts";
import {
  object,
  string,
  type Permissions,
  type PermissionDecision,
  type ToolSpec,
} from "../types.ts";
import type { Turn } from "../turn.ts";
import type { Definition } from "./router.ts";

export const emptyPermissions = (): Permissions => ({
  network: null,
  file_system: null,
});
function names(v: unknown, cwd: string) {
  if (v == null) return [];
  if (!Array.isArray(v)) throw Error("expected an array of permission paths");
  return [
    ...new Set(
      v.map((value) => {
        const path = string(value, "permission path");
        if (!path.trim() || /[\x00-\x1f\x7f]/.test(path))
          throw Error("invalid permission path");
        return path.startsWith("~/") || path === "~"
          ? resolve(homedir(), "." + path.slice(1))
          : resolve(cwd, path);
      }),
    ),
  ];
}

// Model-facing permission paths are ordinary local paths. Do not accept
// a second hidden representation of the request beside the one displayed.
export function parsePermissions(value: unknown, cwd: string): Permissions {
  const req = object(value);
  if (Object.keys(req).some((k) => k !== "network" && k !== "file_system"))
    throw Error("unknown permission type");
  const file = object(req.file_system ?? {});
  const network = object(req.network ?? {});
  if (
    Object.keys(file).some((k) => k !== "read" && k !== "write") ||
    Object.keys(network).some((k) => k !== "enabled") ||
    (network.enabled != null && typeof network.enabled !== "boolean")
  )
    throw Error("unsupported permission request");
  const read = names(file.read, cwd);
  const write = names(file.write, cwd);
  return {
    network: network.enabled === true ? { enabled: true } : null,
    file_system:
      read.length || write.length
        ? {
            ...(read.length ? { read } : {}),
            ...(write.length ? { write } : {}),
          }
        : null,
  };
}
export function describePermissions(value: Permissions) {
  return [
    ...(value.file_system?.read ?? []).map((p) => "读取  " + p),
    ...(value.file_system?.write ?? []).map((p) => "读写  " + p),
    ...(value.network ? ["允许访问网络"] : []),
  ].join("\n");
}
export const hasPermissions = (v: Permissions) =>
  !!(v.file_system || v.network);

function intersect(
  turn: Turn,
  requested: Permissions,
  granted: Permissions,
  signal: AbortSignal,
) {
  return turn.system.call<Permissions>(
    "permissions/intersect",
    { requested, granted },
    signal,
  );
}
export async function preparePermissions(
  turn: Turn,
  value: unknown,
  signal: AbortSignal,
) {
  const request = parsePermissions(value, turn.settings.root);
  if (!hasPermissions(request))
    throw Error("request_permissions requires at least one permission");
  const prepared = await intersect(turn, request, request, signal);
  if (!hasPermissions(prepared)) throw Error("no grantable permission");
  return prepared;
}
export function shellSpec(turn: Turn): ToolSpec {
  const spec = directSpec("exec_command");
  if (turn.settings.features?.exec_permission_approvals) {
    const properties = object(object(spec.parameters).properties);
    Object.assign(properties, structuredClone(assets.permissions.exec));
  }
  return spec;
}
export function permissionTools(turn: Turn): Definition[] {
  if (!turn.settings.features?.request_permissions_tool) return [];
  const ns = assets.permissions.request;
  return [
    {
      spec: structuredClone(ns.tools![0]!),
      namespace: ns.name,
      deferred: true,
      run: async (raw, { callId, signal }) => {
        const args = object(raw);
        const env = args.environment_id ?? args.environmentId;
        if (env != null && env !== "local") throw Error("unknown environment");
        const reason = args.reason == null ? undefined : string(args.reason);
        const req = parsePermissions(args.permissions, turn.settings.root);
        if (!hasPermissions(req))
          throw Error("request_permissions requires at least one permission");
        const result: PermissionDecision = {
          scope: "turn",
          permissions: emptyPermissions(),
        };
        if (
          turn.automatic ||
          (turn.options.interactive &&
            turn.settings.approval !== "never" &&
            turn.ui.permissions)
        ) {
          const request = await preparePermissions(turn, req, signal);
          const decision = turn.automatic
            ? (await turn.approve(
                {
                  kind: "permissions",
                  title: "请求额外权限",
                  sourceId: callId,
                  cwd: turn.settings.root,
                  permissions: request,
                  explanation: reason,
                  detail: describePermissions(request),
                  unsandboxed: false,
                },
                signal,
              ))
              ? { scope: "turn", permissions: request }
              : undefined
            : await turn.ui.permissions!(
                {
                  callId,
                  reason,
                  cwd: turn.settings.root,
                  permissions: request,
                },
                signal,
              );
          signal.throwIfAborted();
          if (decision && hasPermissions(decision.permissions)) {
            const allowed = await intersect(
              turn,
              request,
              decision.permissions,
              signal,
            );
            signal.throwIfAborted();
            if (hasPermissions(allowed)) {
              result.permissions = allowed;
              result.scope = decision.scope === "session" ? "session" : "turn";
              const list =
                result.scope === "session" ? turn.state.grants : turn.grants;
              if (
                !list.some((v) => JSON.stringify(v) === JSON.stringify(allowed))
              )
                list.push(allowed);
            }
          }
        }
        return { output: JSON.stringify(result), value: result };
      },
    },
  ];
}
