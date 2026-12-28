// Port of OpenAI Codex rust-v0.181.0-alpha.32 core-plugins/src/{installed_marketplaces,
// manager,marketplace_add,marketplace_remove,marketplace_upgrade}.rs (Apache-2.0).
// The installation cache and user config move together. Sources are never
// removed, even when a user adds a local Git working directory.
import { lstat, mkdir, mkdtemp, rename, rm, writeFile } from "node:fs/promises";
import { dirname, join } from "node:path";
import { isDeepStrictEqual } from "node:util";
import { errorText, type Settings } from "../types.ts";
import type { Requests } from "../system.ts";
import {
  activeVersion,
  cacheBase,
  directory,
  inside,
  manifest,
  marketplacePaths,
  readJson,
  readMarket,
  segment,
  selection,
  type ExtensionConfig,
  type Market,
  type MarketSource,
  type PluginEntry,
} from "./manifest.ts";
import {
  checkout,
  copyPackage,
  materialize,
  parseMarket,
  privateDir,
  replaceTree,
  revision,
} from "./materialize.ts";

interface Snapshot {
  version: string;
  config: ExtensionConfig;
}
type MarketError = { marketplaceName: string; path: string; message: string };
function identity(m: MarketSource) {
  return JSON.stringify([
    m.source_type,
    m.source,
    m.ref ?? null,
    m.sparse_paths ?? [],
  ]);
}
export function pluginEnabled(config: ExtensionConfig, id: string) {
  const items = config.plugins;
  return (
    !!items &&
    Object.hasOwn(items, id) &&
    (items[id]?.enabled ?? items._default?.enabled ?? true)
  );
}
export function marketplaceSource(market: Market) {
  const src = market.source;
  return src ? { sourceType: src.source_type, source: src.source } : undefined;
}
export class Catalog {
  readonly system: Requests;
  readonly settings: Settings;
  readonly signal: AbortSignal;
  readonly init: unknown;
  readonly home: string;
  readonly gitRoot: string;
  constructor(
    system: Requests,
    settings: Settings,
    init: unknown,
    signal: AbortSignal,
  ) {
    this.system = system;
    this.settings = settings;
    this.init = init;
    this.signal = signal;
    this.home = settings.home;
    this.gitRoot = join(settings.home, ".tmp", "marketplaces");
  }
  #snapshot() {
    return this.system.call<Snapshot>(
      "config/read",
      { init: this.init, extensionConfig: true },
      this.signal,
    );
  }
  async #write(
    s: Snapshot,
    section: "plugins" | "marketplaces",
    id: string,
    value: unknown,
  ) {
    this.signal.throwIfAborted();
    const keyPath = section + "." + JSON.stringify(id);
    // Do not interrupt a commit after the configuration writer has acquired
    // its lock. The outcome determines whether to roll back the cache.
    const result = await this.system.call<{ failure?: string }>(
      "config/batch",
      {
        init: this.init,
        expectedVersion: s.version,
        edits: [
          {
            keyPath,
            value,
            mergeStrategy: value === null ? "replace" : "upsert",
          },
        ],
      },
    );
    if (result.failure)
      throw Error("plugin config write failed: " + result.failure);
  }
  async #mutate<T>(
    location: string,
    operation: (s: Snapshot, stage: string) => Promise<T>,
  ) {
    const path = await privateDir(this.home, join(this.home, "plugins"));
    await this.system.call("plugins/acquire", { path });
    try {
      const staging = await privateDir(this.home, join(location, ".staging"));
      const tmp = await mkdtemp(join(staging, "plugin-"));
      try {
        return await operation(await this.#snapshot(), tmp);
      } finally {
        // Do not destroy a backup if a failed filesystem operation prevented rollback.
        if (!(await lstat(join(tmp, "previous")).catch(() => false)))
          await rm(tmp, { recursive: true, force: true });
      }
    } finally {
      await this.system.call("plugins/release", { path });
    }
  }
  #marketRoot(name: string, source: MarketSource) {
    return source.source_type === "git"
      ? join(this.gitRoot, segment(name))
      : source.source;
  }
  async markets(filter?: string, additional: string[] = []) {
    const { config } = await this.#snapshot();
    const markets: Market[] = [],
      errors: MarketError[] = [];
    const roots = new Set<string>();
    const add = async (
      root: string,
      expected?: string,
      source?: MarketSource,
    ) => {
      if (roots.has(root)) return;
      roots.add(root);
      try {
        const market = await readMarket(root, source);
        if (expected && market.name !== expected)
          throw Error("configured name does not match marketplace manifest");
        if (!filter || market.name === filter) markets.push(market);
      } catch (e) {
        errors.push({
          marketplaceName: expected ?? root,
          path: root,
          message: errorText(e),
        });
      }
    };
    for (const [name, src] of Object.entries(config.marketplaces ?? {})) {
      if ((filter && filter !== name) || !src.source || !src.source_type)
        continue;
      await add(this.#marketRoot(name, src), name, src);
    }
    const approved = this.settings.trusted
      ? additional.filter(
          (root) =>
            inside(this.settings.root, root) ||
            inside(root, this.settings.root),
        )
      : [];
    for (const root of new Set([this.home, ...approved])) {
      if (!(await directory(root).catch(() => null))) continue;
      for (const file of marketplacePaths)
        if (await lstat(join(root, file)).catch(() => false)) {
          await add(root);
          break;
        }
    }
    return { markets, errors, config };
  }
  async list(filter?: string, additional: string[] = []) {
    const { markets, errors, config } = await this.markets(filter, additional);
    const result = [];
    for (const market of markets) {
      const plugins = [];
      for (const entry of market.plugins) {
        const {
          pluginId,
          name,
          marketplaceName,
          source,
          installPolicy,
          authPolicy,
        } = entry;
        const current = await activeVersion(this.home, pluginId);
        const installed =
          !!current &&
          !!config.plugins &&
          Object.hasOwn(config.plugins, pluginId);
        const local = entry.manifest?.version ?? entry.fallback.version;
        const version =
          (installed ? current : undefined) ??
          (typeof local === "string" ? local : null);
        const enabled = installed && pluginEnabled(config, pluginId);
        const row = {
          pluginId,
          name,
          marketplaceName,
          version,
          installed,
          enabled,
          source,
          marketplaceSource: marketplaceSource(market),
          installPolicy,
          authPolicy,
        };
        plugins.push({ entry, row });
      }
      result.push({ market, plugins });
    }
    return { catalogs: result, errors };
  }
  async addMarket(raw: string, ref?: string, sparse?: string[]) {
    const src = await parseMarket(raw, this.settings.root, ref, sparse);
    return this.#mutate(this.gitRoot, async (s, tmp) => {
      const all = s.config.marketplaces ?? {};
      for (const [name, existing] of Object.entries(all)) {
        if (identity(existing) !== identity(src)) continue;
        const root = this.#marketRoot(name, src);
        if (!(await lstat(root).catch(() => false))) continue;
        if ((await readMarket(root)).name !== name)
          throw Error("configured name does not match marketplace manifest");
        return {
          marketplaceName: name,
          installedRoot: root,
          alreadyAdded: true,
        };
      }
      const stage = join(tmp, "checkout");
      if (src.source_type === "git")
        await checkout(
          stage,
          src.source,
          this.signal,
          src.ref,
          src.sparse_paths,
        );
      const { name } = await readMarket(
        src.source_type === "local" ? src.source : stage,
      );
      const installedRoot = this.#marketRoot(name, src);
      if (
        (Object.hasOwn(all, name) && identity(all[name]!) !== identity(src)) ||
        (src.source_type === "git" &&
          (await lstat(installedRoot).catch(() => false)))
      )
        throw Error(
          "marketplace '" +
            name +
            "' is already added from a different source; remove it before adding this source",
        );
      const commit = () => this.#write(s, "marketplaces", name, src);
      if (src.source_type === "git")
        await replaceTree(installedRoot, stage, tmp, commit);
      else await commit();
      return { marketplaceName: name, installedRoot, alreadyAdded: false };
    });
  }
  async removeMarket(name: string) {
    segment(name);
    return this.#mutate(this.gitRoot, async (s, tmp) => {
      const all = s.config.marketplaces ?? {};
      if (!Object.hasOwn(all, name))
        throw Error(
          "marketplace `" + name + "` is not configured or installed",
        );
      const src = all[name]!;
      const root = this.#marketRoot(name, src);
      const commit = () => this.#write(s, "marketplaces", name, null);
      let installedRoot: string | null = null;
      if (src.source_type === "git" && (await lstat(root).catch(() => false))) {
        await replaceTree(root, undefined, tmp, commit);
        installedRoot = root;
      } else await commit();
      return { marketplaceName: name, installedRoot };
    });
  }
  async upgrade(name?: string) {
    if (name) segment(name);
    const { config } = await this.#snapshot();
    const selectedMarketplaces = Object.entries(config.marketplaces ?? {})
      .filter(([n, src]) => (!name || name === n) && src.source_type === "git")
      .map(([n]) => segment(n))
      .sort();
    if (!selectedMarketplaces.length && name)
      throw Error(
        "marketplace `" + name + "` is not configured as a Git marketplace",
      );
    const upgradedRoots: string[] = [],
      errors: { marketplaceName: string; message: string }[] = [];
    for (const key of selectedMarketplaces) {
      try {
        await this.#mutate(this.gitRoot, async (s, tmp) => {
          const src = s.config.marketplaces?.[key];
          if (!src || identity(src) !== identity(config.marketplaces![key]!))
            throw Error("marketplace source changed");
          const dest = this.#marketRoot(key, src);
          const stage = join(tmp, "checkout");
          await checkout(
            stage,
            src.source,
            this.signal,
            src.ref,
            src.sparse_paths,
          );
          const { name } = await readMarket(stage);
          if (name !== key) throw Error("marketplace name changed to " + name);
          const file = ".codex-marketplace-install.json";
          const metadata = {
            source_type: "git",
            source: src.source,
            ref_name: src.ref ?? null,
            sparse_paths: src.sparse_paths ?? [],
            revision: await revision(stage, this.signal),
          };
          if (await directory(dest).catch(() => false)) {
            const current = await readJson(dest, file).catch(() => null);
            if (
              isDeepStrictEqual(current, metadata) &&
              (await readMarket(dest).then(
                (m) => m.name === key,
                () => false,
              ))
            )
              return;
          }
          await rm(join(stage, file), { force: true });
          await writeFile(
            join(stage, file),
            JSON.stringify(metadata, null, 2),
            { flag: "wx", mode: 0o600 },
          );
          await replaceTree(dest, stage, tmp, async () => {
            if ((await this.#snapshot()).version !== s.version)
              throw Error("marketplace configuration changed");
          });
          upgradedRoots.push(dest);
        });
      } catch (e) {
        this.signal.throwIfAborted();
        errors.push({ marketplaceName: key, message: errorText(e) });
      }
    }
    return { selectedMarketplaces, upgradedRoots, errors };
  }
  async install(id: string, expectedPath?: string) {
    const selected = selection(id);
    const { name, marketplaceName } = selected;
    if (this.settings.features?.plugins === false)
      throw Error("plugins feature is disabled");
    return this.#mutate(join(this.home, "plugins"), async (s, tmp) => {
      const { markets, errors } = await this.markets(marketplaceName);
      if (errors.length) throw Error(errors[0]!.message);
      const market = markets.find(
        (m) => !expectedPath || m.path === expectedPath,
      );
      if (!market)
        throw Error("marketplace `" + marketplaceName + "` was not found");
      const entry = market.plugins.find((p) => p.pluginId === id);
      if (!entry)
        throw Error(
          "plugin `" +
            name +
            "` was not found in marketplace `" +
            marketplaceName +
            "`",
        );
      if (entry.installPolicy === "NOT_AVAILABLE")
        throw Error(
          "plugin `" +
            name +
            "` is not available for install in marketplace `" +
            marketplaceName +
            "`",
        );
      const path = await materialize(entry.source, tmp, this.signal);
      if (entry.source.source === "local" && inside(path, this.home))
        throw Error("plugin source contains user state");
      const stage = join(tmp, "next");
      await mkdir(stage, { mode: 0o700 });
      const working = join(tmp, "package-copy");
      await copyPackage(path, working, this.signal);
      const version = await finalize(working, entry);
      const base = cacheBase(this.home, id);
      await privateDir(this.home, dirname(base));
      await rename(working, join(stage, version));
      await replaceTree(base, stage, tmp, () =>
        this.#write(s, "plugins", id, { enabled: true }),
      );
      return {
        ...selected,
        version,
        installedPath: join(base, version),
        authPolicy: entry.authPolicy,
      };
    });
  }
  async remove(id: string) {
    const selected = selection(id);
    return this.#mutate(join(this.home, "plugins"), async (s, tmp) => {
      const base = cacheBase(this.home, id);
      const commit = async () => {
        if (s.config.plugins && Object.hasOwn(s.config.plugins, id))
          await this.#write(s, "plugins", id, null);
      };
      if (await lstat(base).catch(() => false))
        await replaceTree(base, undefined, tmp, commit);
      else await commit();
      return selected;
    });
  }
  async setEnabled(id: string, enabled: boolean) {
    selection(id);
    return this.#mutate(join(this.home, "plugins"), async (s) => {
      if (!s.config.plugins || !Object.hasOwn(s.config.plugins, id))
        throw Error("plugin is not installed: " + id);
      await this.#write(s, "plugins", id, { enabled });
      return { pluginId: id, enabled };
    });
  }
}
async function finalize(path: string, entry: PluginEntry) {
  let info = await manifest(path);
  if (!info) {
    info = entry.fallback;
    await mkdir(join(path, ".codex-plugin"), { recursive: true, mode: 0o700 });
    await writeFile(
      join(path, ".codex-plugin", "plugin.json"),
      JSON.stringify(info),
      { flag: "wx", mode: 0o600 },
    );
  }
  if (info.name !== entry.name)
    throw Error("plugin manifest name does not match the marketplace entry");
  return segment(info.version ?? "local", "version");
}
