// Port of OpenAI Codex rust-v0.181.0-alpha.32 app-server plugin and marketplace
// processors. Resolve user-selected manifests in the same catalog as the CLI.
import { join, relative, resolve, isAbsolute } from "node:path";
import { realpath } from "node:fs/promises";
import { randomUUID } from "node:crypto";
import type { PluginSummary } from "@codex-v2/PluginSummary";
import type { PluginInterface } from "@codex-v2/PluginInterface";
import type { PluginDetail } from "@codex-v2/PluginDetail";
import type { PluginSource } from "@codex-v2/PluginSource";
import type { PluginMarketplaceEntry } from "@codex-v2/PluginMarketplaceEntry";
import type { PluginHookSummary } from "@codex-v2/PluginHookSummary";
import {
  Catalog,
  hookDeclarations,
  record,
  string,
  skills,
  pluginCapabilities,
  projectPath,
  type Dict,
  type Settings,
  type PluginEntry,
  type PluginSource as Source,
} from "@cordiact/agent";
import { answer, RpcError } from "./connection.ts";
import { page } from "./protocol.ts";

function source(s: Source): PluginSource {
  if (s.source === "local") return { type: "local", path: s.path };
  if (s.source === "npm")
    return {
      type: "npm",
      package: s.package,
      version: s.version ?? null,
      registry: s.registry ?? null,
    };
  return {
    type: "git",
    url: s.url,
    path: s.path ?? null,
    refName: s.ref ?? null,
    sha: s.sha ?? null,
  };
}
function strings(value: unknown) {
  if (value == null) return [];
  if (!Array.isArray(value) || value.some((v) => typeof v !== "string"))
    throw Error("expected an array of strings");
  return value as string[];
}
const optional = (v: unknown) => (v == null ? undefined : string(v));
function display(entry: PluginEntry): PluginInterface | null {
  const item = entry.manifest?.interface ?? entry.fallback.interface;
  if (!record(item)) return null;
  const field = (key: string) =>
    typeof item[key] === "string" ? item[key] : null;
  const file = (path: string | null) => {
    if (!path || entry.source.source !== "local" || isAbsolute(path))
      return null;
    const target = resolve(entry.source.path, path);
    const rel = relative(entry.source.path, target);
    return rel === ".." || rel.startsWith("../") ? null : target;
  };
  return {
    displayName: field("displayName"),
    shortDescription: field("shortDescription"),
    longDescription: field("longDescription"),
    developerName: field("developerName"),
    category: field("category"),
    capabilities: strings(item.capabilities),
    websiteUrl: field("websiteUrl"),
    privacyPolicyUrl: field("privacyPolicyUrl"),
    termsOfServiceUrl: field("termsOfServiceUrl"),
    defaultPrompt:
      typeof item.defaultPrompt === "string"
        ? [item.defaultPrompt]
        : Array.isArray(item.defaultPrompt)
          ? strings(item.defaultPrompt)
          : null,
    brandColor: field("brandColor"),
    composerIcon: file(field("composerIcon")),
    composerIconUrl: null,
    logo: file(field("logo")),
    logoDark: file(field("logoDark")),
    logoUrl: null,
    logoUrlDark: null,
    screenshots: strings(item.screenshots).flatMap((s) => file(s) ?? []),
    screenshotUrls: [],
  };
}

type Listed = Awaited<
  ReturnType<Catalog["list"]>
>["catalogs"][number]["plugins"][number];
function summary(home: string, { entry, row }: Listed): PluginSummary {
  const {
    pluginId,
    name,
    installed,
    enabled,
    installPolicy,
    authPolicy,
    version,
    marketplaceName,
  } = row;
  const local = entry.manifest?.version ?? entry.fallback.version;
  return {
    id: pluginId,
    remotePluginId: null,
    version: null,
    localVersion: typeof local === "string" ? local : null,
    installedPath:
      installed && typeof version === "string"
        ? join(home, "plugins", "cache", marketplaceName, name, version)
        : null,
    name,
    shareContext: null,
    source: source(entry.source),
    installed,
    installedAt: null,
    enabled,
    installPolicy,
    installPolicySource: null,
    mustShowInstallationInterstitial: null,
    authPolicy,
    availability: "AVAILABLE",
    disabledReason: null,
    eligiblePlanTypes: null,
    interface: display(entry),
    keywords: strings(entry.manifest?.keywords ?? entry.fallback.keywords),
  };
}

function hooks(id: string, path: string, config?: Dict): PluginHookSummary[] {
  return hookDeclarations(
    record(config?.hooks) ? config.hooks : (config ?? {}),
  ).map(({ eventName, suffix }) => ({
    key: id + ":" + path + ":" + suffix,
    eventName,
  }));
}
async function detail(
  c: Settings,
  path: string,
  item: Listed,
): Promise<PluginDetail> {
  const { entry } = item;
  const info = entry.manifest ?? entry.fallback;
  const root = entry.source.source === "local" ? entry.source.path : null;
  const result: PluginDetail = {
    marketplaceName: entry.marketplaceName,
    marketplacePath: path,
    summary: summary(c.home, item),
    shareUrl: null,
    description: typeof info.description === "string" ? info.description : null,
    skills: [],
    onboardingSkill: null,
    hooks: [],
    apps: [],
    appTemplates: [],
    mcpServers: [],
    scheduledTasks: null,
  };
  if (!root) return result;
  const features = await pluginCapabilities(root, info);
  const pkg = {
    root,
    name: entry.name,
    id: entry.pluginId,
    version: "local",
    skills: features.skills,
    servers: Object.keys(features.servers).sort(),
  };
  result.skills = (
    await skills({ ...c, packages: [pkg] }, [], true, entry.pluginId)
  ).map((s) => ({
    name: s.name,
    description: s.description,
    shortDescription: s.shortDescription ?? null,
    interface: s.interface
      ? {
          ...Object.fromEntries(
            Object.entries(s.interface).filter(([, value]) => value != null),
          ),
          iconSmallUrl: s.interface.iconSmallUrl,
          iconLargeUrl: s.interface.iconLargeUrl,
        }
      : null,
    path: s.path,
    enabled: s.enabled,
  }));
  if (typeof info.onboardingSkill === "string") {
    const file = join(root, info.onboardingSkill);
    result.onboardingSkill =
      result.skills.find(
        (x) => x.path === file || x.path === join(file, "SKILL.md"),
      ) ?? null;
  }
  result.hooks = hooks(entry.pluginId, features.hookFile, features.hooks);
  result.mcpServers = pkg.servers;
  return result;
}

export async function pluginRequest(
  manager: Catalog,
  method: string,
  p: Dict,
  notify?: (method: string, params: unknown) => void,
) {
  const transactionId = randomUUID();
  const reason = (error: unknown) => {
    const value =
      error instanceof Error ? error.message : "plugin transaction failed";
    return value
      .replaceAll(manager.settings.home, "<home>")
      .replace(/Bearer\s+\S+/gi, "Bearer <redacted>")
      .slice(0, 512);
  };
  const completed = (result: unknown, operation = method) =>
    answer(result, () => {
      const partial =
        record(result) &&
        Array.isArray(result.errors) &&
        result.errors.length > 0;
      notify?.(
        partial ? "plugin/transaction/failed" : "plugin/transaction/completed",
        partial
          ? {
              transactionId,
              operation,
              status: "failed",
              reason: "one or more marketplace upgrades failed",
            }
          : {
              transactionId,
              operation,
              status: "completed",
              result,
            },
      );
    });
  const failed = (operation = method, error: unknown): never => {
    notify?.("plugin/transaction/failed", {
      transactionId,
      operation,
      status: "failed",
      reason: reason(error),
    });
    throw error;
  };
  const run = async <T>(operation: string, task: () => Promise<T>) => {
    try {
      return await task();
    } catch (error) {
      return failed(operation, error);
    }
  };
  switch (method) {
    case "plugin/setEnabled":
      return completed(
        await run(method, () =>
          manager.setEnabled(string(p.id), p.enabled === true),
        ),
      );
    case "marketplace/add":
      return completed(
        await run(method, () =>
          manager.addMarket(
            string(p.source),
            optional(p.refName),
            strings(p.sparsePaths),
          ),
        ),
      );
    case "marketplace/remove":
      return completed(
        await run(method, () =>
          manager.removeMarket(string(p.marketplaceName)),
        ),
      );
    case "marketplace/upgrade":
      return completed(
        await run(method, () => manager.upgrade(optional(p.marketplaceName))),
      );
    case "plugin/uninstall":
      await run(method, () => manager.remove(string(p.pluginId)));
      return completed({ pluginId: string(p.pluginId) });
    case "plugin/reconcile": {
      // Local installs take effect synchronously. Report changed remote packages
      // only when there is a remote reconciler for this provider.
      if (
        manager.settings.provider === "openai" &&
        manager.settings.features?.remote_plugin === true
      )
        throw new RpcError(
          -32600,
          "remote plugin reconciliation is unavailable",
        );
      return answer({
        changedPlugins: [],
        failedRemotePluginIds: [],
        failedMaterializationRemotePluginIds: [],
      });
    }
  }
  if (p.remoteMarketplaceName != null)
    throw new RpcError(
      -32600,
      "remote plugin catalogs require the hosted plugin service",
    );
  const c = manager.settings;
  const roots: string[] = [];
  for (const dir of strings(p.cwds)) {
    if (!isAbsolute(dir)) throw Error("expected an absolute marketplace cwd");
    if (!c.trusted) continue;
    const path = await realpath(dir);
    const scope = relative(c.root, path);
    if (scope === ".." || scope.startsWith("../") || isAbsolute(scope))
      continue;
    roots.push(...(await projectPath(path)));
  }
  const local =
    p.marketplaceKinds == null || strings(p.marketplaceKinds).includes("local");
  const { catalogs, errors } = local
    ? await manager.list(undefined, roots)
    : { catalogs: [], errors: [] };
  if (method === "plugin/read" || method === "plugin/install") {
    const path = string(p.marketplacePath, "marketplacePath");
    const { plugins } = catalogs.find((x) => x.market.path === path) ?? {};
    const name = string(p.pluginName);
    const plugin = plugins?.find((x) => x.entry.name === name);
    if (!plugin) throw new RpcError(-32600, "unknown plugin or marketplace");
    if (method === "plugin/read")
      return answer({ plugin: await detail(c, path, plugin) });
    const result = await run(method, () =>
      manager.install(plugin.entry.pluginId, path),
    );
    return completed({ authPolicy: result.authPolicy, appsNeedingAuth: [] });
  }
  const suggestions = new Set(strings(p.installSuggestionPluginNames));
  const marketplaces: PluginMarketplaceEntry[] = [];
  for (const { market, plugins } of catalogs) {
    const rows = plugins
      .filter(
        (p) =>
          method !== "plugin/installed" ||
          p.row.installed ||
          suggestions.has(p.entry.name),
      )
      .map((item) => summary(c.home, item));
    if (method === "plugin/installed" && !rows.length) continue;
    marketplaces.push({
      name: market.name,
      path: market.path,
      interface: market.displayName
        ? { displayName: market.displayName }
        : null,
      plugins: rows,
    });
  }
  if (method === "plugin/search") {
    const query = string(p.searchTerm).toLowerCase().trim();
    const results = marketplaces.flatMap((m) =>
      m.plugins
        .filter((plugin) =>
          [
            plugin.name,
            plugin.interface?.displayName,
            plugin.interface?.shortDescription,
            ...plugin.keywords,
          ].some((x) => x?.toLowerCase().includes(query)),
        )
        .map((plugin) => ({
          plugin,
          marketplaceName: m.name,
          marketplacePath: m.path,
        })),
    );
    return answer(page(results, p));
  }
  return answer({
    marketplaces,
    marketplaceLoadErrors: errors.map((e) => ({
      marketplacePath: e.path,
      message: e.message,
    })),
    ...(method === "plugin/list" ? { featuredPluginIds: [] } : {}),
  });
}
