import { readdir } from "node:fs/promises";
import { join } from "node:path";
import {
  ProfileStore,
  assets,
  object,
  string,
  type BundleRef,
  type ProfileManifest,
  type Settings,
} from "@cordiact/agent";
import type { Dict } from "@cordiact/agent";
import { answer, RpcError } from "./connection.ts";

function store(settings: Settings) {
  return new ProfileStore(settings.home, assets.version);
}

function bundle(value: unknown): BundleRef {
  const raw = object(value);
  const source = object(raw.source);
  if (source.type === "local") {
    if (typeof source.path !== "string" || !source.path.startsWith("/"))
      throw new RpcError(-32600, "local bundle paths must be absolute");
    return {
      id: string(raw.id),
      enabled: raw.enabled !== false,
      source: { type: "local", path: source.path },
    };
  }
  if (source.type === "git") {
    return {
      id: string(raw.id),
      enabled: raw.enabled !== false,
      source: {
        type: "git",
        url: string(source.url),
        commit: string(source.commit),
        ...(source.subdir == null ? {} : { subdir: string(source.subdir) }),
      },
    };
  }
  if (source.type === "npm") {
    return {
      id: string(raw.id),
      enabled: raw.enabled !== false,
      source: {
        type: "npm",
        package: string(source.package),
        version: string(source.version),
        ...(source.registry == null
          ? {}
          : { registry: string(source.registry) }),
        ...(source.integrity == null
          ? {}
          : { integrity: string(source.integrity) }),
      },
    };
  }
  throw new RpcError(-32600, "unsupported bundle source");
}

export async function profileRequest(
  settings: Settings,
  method: string,
  params: Dict,
  notify?: (method: string, params: unknown) => void,
) {
  const manager = store(settings);
  const safeReason = (value: string) =>
    value
      .replaceAll(settings.home, "<home>")
      .replace(/Bearer\s+\S+/gi, "Bearer <redacted>")
      .slice(0, 512);
  switch (method) {
    case "profile/list": {
      const root = join(settings.home, "profiles");
      const names = await readdir(root, { withFileTypes: true }).catch(
        () => [],
      );
      const data = [];
      for (const entry of names) {
        if (!entry.isDirectory()) continue;
        const profile = await manager.read(entry.name).catch(() => undefined);
        if (profile)
          data.push({
            name: profile.name,
            codex: profile.codex,
            bundles: profile.bundles.length,
          });
      }
      return answer({ data });
    }
    case "profile/read": {
      const profile = await manager.read(string(params.name));
      return answer({ profile });
    }
    case "profile/transaction": {
      const name = string(params.name);
      const operation = string(params.operation);
      const result = await manager.transact(
        name,
        (current) => {
          const bundles = [...current.bundles];
          if (operation === "install" || operation === "update") {
            const next = bundle(params.bundle);
            const index = bundles.findIndex((item) => item.id === next.id);
            if (index >= 0) bundles[index] = next;
            else bundles.push(next);
          } else if (operation === "remove") {
            const id = string(params.bundleId);
            const index = bundles.findIndex((item) => item.id === id);
            if (index < 0) throw Error("bundle is not installed");
            bundles.splice(index, 1);
          } else if (operation === "enable" || operation === "disable") {
            const id = string(params.bundleId);
            const index = bundles.findIndex((item) => item.id === id);
            if (index < 0) throw Error("bundle is not installed");
            bundles[index] = {
              ...bundles[index]!,
              enabled: operation === "enable",
            };
          } else {
            throw Error("unknown profile transaction");
          }
          return { ...current, bundles } satisfies ProfileManifest;
        },
        (profile) => manager.validate(name, profile),
      );
      if (result.status === "rolled-back") {
        notify?.("plugin/transaction/failed", {
          operationId: result.operationId,
          operation,
          status: "failed",
          reason: safeReason(result.reason ?? "profile transaction failed"),
        });
        throw new RpcError(
          -32600,
          result.reason ?? "profile transaction failed",
          result,
        );
      }
      return answer(result, () =>
        notify?.("plugin/transaction/completed", result),
      );
    }
    default:
      throw new RpcError(-32601, "Unknown profile method " + method);
  }
}
