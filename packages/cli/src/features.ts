// Port of Codex rust-v0.180.0 cli/src/main.rs::FeaturesSubcommand,
// core/src/config/edit.rs and app-server/src/request_processors/catalog_processor.rs.
import { assets, record, type Dict, type System } from "@cordiact/agent";
import type { ExperimentalFeature } from "@codex-v2/ExperimentalFeature";
import type { ExperimentalFeatureListResponse } from "@codex-v2/ExperimentalFeatureListResponse";
import { RpcError } from "./server/connection.ts";
import type { Args } from "./args.ts";

interface FeatureSnapshot {
  config: { features?: Dict };
  user: { version: string };
}
export function featureCatalog(flags: unknown): ExperimentalFeature[] {
  return assets.features.map((spec) => {
    const [key, sub] = spec.name.split(".");
    const value = record(flags) ? flags[key!] : undefined;
    const enabled = record(value)
      ? value[
          sub ??
            (key === "send_message_to_user_async" ? "root_agent" : "enabled")
        ]
      : sub
        ? undefined
        : value;
    return {
      ...spec,
      enabled: typeof enabled === "boolean" ? enabled : spec.defaultEnabled,
    };
  });
}

export async function featurePage(
  system: System,
  init: Args["init"],
  params: Dict,
  isolated = false,
): Promise<ExperimentalFeatureListResponse> {
  const { names, limit, compact, cursor } = params;
  if (
    names != null &&
    (!Array.isArray(names) || names.some((name) => typeof name !== "string"))
  )
    throw Error("expected feature names");
  if (
    limit != null &&
    (typeof limit !== "number" ||
      !Number.isInteger(limit) ||
      limit < 0 ||
      limit > 0xffffffff)
  )
    throw Error("invalid feature limit");
  if (compact != null && typeof compact !== "boolean")
    throw Error("expected compact boolean");
  const snapshot = await system.call<FeatureSnapshot>("config/read", { init });
  const all = featureCatalog(snapshot.config.features).filter(
    (row) => !names || names.includes(row.name),
  );
  if (isolated) for (const feature of all) feature.enabled = false;
  if (
    cursor != null &&
    (typeof cursor !== "string" ||
      !/^\+?\d+$/.test(cursor) ||
      cursor.length > 32 ||
      BigInt(cursor) > 0xffffffffffffffffn)
  )
    throw new RpcError(-32600, "invalid cursor: " + String(cursor));
  const start = Number(cursor ?? 0);
  if (start > all.length)
    throw new RpcError(
      -32600,
      "cursor " + start + " exceeds total feature flags " + all.length,
    );
  const end = Math.min(all.length, start + Math.max(1, limit ?? all.length));
  const data = all.slice(start, end);
  const nextCursor = end < all.length ? String(end) : null;
  if (compact && data.length)
    return {
      data: [],
      states: data.map(({ name, stage, enabled, defaultEnabled }) => [
        name,
        stage,
        enabled,
        defaultEnabled,
      ]),
      nextCursor,
    };
  return { data, nextCursor };
}

export async function features(
  args: Args,
  flags: unknown,
  system: System,
  signal: AbortSignal,
  print: (value: unknown) => unknown,
) {
  const [action, supplied] = args.words;
  const name =
    supplied && Object.hasOwn(assets.featureAliases, supplied)
      ? assets.featureAliases[supplied]
      : supplied;
  if (action === "list" && args.words.length === 1) {
    const list = featureCatalog(flags).sort((a, b) =>
      a.name < b.name ? -1 : a.name === b.name ? 0 : 1,
    );
    if (args.v.json) print(list);
    else {
      const rows = list.map(({ name, stage, enabled }) => ({
        name,
        stage:
          stage === "underDevelopment"
            ? "under development"
            : stage === "beta"
              ? "experimental"
              : stage,
        enabled,
      }));
      const keyWidth = Math.max(...rows.map((r) => r.name.length));
      const stageWidth = Math.max(...rows.map((r) => r.stage.length));
      for (const row of rows)
        print(
          [
            row.name.padEnd(keyWidth),
            row.stage.padEnd(stageWidth),
            row.enabled,
          ].join("  "),
        );
    }
    return;
  }
  if (
    (action !== "enable" && action !== "disable") ||
    !name ||
    args.words.length !== 2
  )
    throw Error("用法  cordiact features list | enable 名称 | disable 名称");
  const feature = assets.features.find((spec) => spec.name === name);
  if (!feature)
    throw Error("未移植或未知的功能，使用 cordiact features list 查看");
  const enabled = action === "enable";
  const { init } = args;
  const snapshot = await system.call<FeatureSnapshot>(
    "config/read",
    { init },
    signal,
  );
  // Don't pin a default-off switch to false. Keep the nested v2 settings
  // even when disabling that feature. Rust performs a versioned TOML edit.
  const nested =
    !enabled &&
    [
      "multi_agent_v2",
      "network_proxy",
      "sleep_tool",
      "runtime_agent_instances",
      "guardianv2",
      "guardianv3",
      "send_message_to_user_async",
      "code_mode",
    ].includes(name);
  const field =
    name === "send_message_to_user_async" ? ".root_agent" : ".enabled";
  const result = await system.call<{ failure?: string }>(
    "config/batch",
    {
      init,
      expectedVersion: snapshot.user.version,
      edits: [
        {
          keyPath: "features." + name + (nested ? field : ""),
          value: enabled || feature.defaultEnabled || nested ? enabled : null,
          mergeStrategy: "replace",
        },
      ],
    },
    signal,
  );
  if (result.failure === "configVersionConflict")
    throw Error("配置已被其他进程修改，请重新读取后再试");
  if (result.failure) throw Error("配置未通过检查，未写入");
  print(
    args.v.json
      ? { name, enabled }
      : (enabled ? "Enabled" : "Disabled") +
          " feature `" +
          name +
          "` in config.toml.",
  );
}
