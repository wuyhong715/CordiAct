// Port of OpenAI Codex rust-v0.180.0 app-server plugin and marketplace
// processors. Resolve user-selected manifests in the same catalog as the CLI.
import { join, relative, resolve, isAbsolute } from "node:path";
import type { PluginSummary } from "@codex-v2/PluginSummary";
import type { PluginInterface } from "@codex-v2/PluginInterface";
import type { PluginDetail } from "@codex-v2/PluginDetail";
import type { PluginSource } from "@codex-v2/PluginSource";
import type { PluginMarketplaceEntry } from "@codex-v2/PluginMarketplaceEntry";
import type { PluginHookSummary } from "@codex-v2/PluginHookSummary";
import {
  Catalog,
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
function summary({ entry, row }: Listed): PluginSummary {
  const { pluginId, name, installed, enabled, installPolicy, authPolicy } = row;
  const local = entry.manifest?.version ?? entry.fallback.version;
  return {
    id: pluginId,
    remotePluginId: null,
    version: null,
    localVersion: typeof local === "string" ? local : null,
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

function hooks(id: string, path: string, config?: Dict) {
  const entries = record(config?.hooks) ? config.hooks : (config ?? {});
  const result: PluginHookSummary[] = [];
  for (const [event, groups] of Object.entries(entries)) {
    if (!Array.isArray(groups)) continue;
    const eventName = (event.slice(0, 1).toLowerCase() +
      event.slice(1)) as PluginHookSummary["eventName"];
    if (
      ![
        "preModelRequest",
        "postModelRequest",
        "preToolUse",
        "permissionRequest",
        "postToolUse",
        "preCompact",
        "postCompact",
        "sessionStart",
        "sessionEnd",
        "userPromptSubmit",
        "subagentStart",
        "subagentStop",
        "stop",
        "interrupt",
      ].includes(eventName)
    )
      continue;
    const snake = eventName.replace(/[A-Z]/g, (s) => "_" + s.toLowerCase());
    groups.forEach((group, n) => {
      if (record(group) && Array.isArray(group.hooks))
        group.hooks.forEach((_, i) => {
          result.push({ key: [id, path, snake, n, i].join(":"), eventName });
        });
    });
  }
  return result;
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
    summary: summary(item),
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
  result.hooks = hooks(
    entry.pluginId,
    typeof info.hooks === "string"
      ? relative(root, join(root, info.hooks))
      : "hooks/hooks.json",
    features.hooks,
  );
  result.mcpServers = pkg.servers;
  return result;
}

export async function pluginRequest(manager: Catalog, method: string, p: Dict) {
  switch (method) {
    case "marketplace/add":
      return answer(
        await manager.addMarket(
          string(p.source),
          optional(p.refName),
          strings(p.sparsePaths),
        ),
      );
    case "marketplace/remove":
      return answer(await manager.removeMarket(string(p.marketplaceName)));
    case "marketplace/upgrade":
      return answer(await manager.upgrade(optional(p.marketplaceName)));
    case "plugin/uninstall":
      await manager.remove(string(p.pluginId));
      return answer({});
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
    if (c.trusted && (dir === c.root || dir.startsWith(c.root + "/")))
      roots.push(...(await projectPath(dir)));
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
    const result = await manager.install(plugin.entry.pluginId, path);
    return answer({ authPolicy: result.authPolicy, appsNeedingAuth: [] });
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
      .map(summary);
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
