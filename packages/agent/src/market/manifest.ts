// Port of OpenAI Codex rust-v0.180.0 core-plugins/src/{marketplace,loader}.rs,
// core-plugin-common/src/{plugin_id,installed}.rs (Apache-2.0).
import { constants } from "node:fs";
import { lstat, open, readdir, realpath } from "node:fs/promises";
import { join, resolve, isAbsolute, relative } from "node:path";
import { object, record, string, type Dict } from "../types.ts";

export const marketplacePaths = [
  ".agents/plugins/marketplace.json",
  ".agents/plugins/api_marketplace.json",
  ".claude-plugin/marketplace.json",
  ".cursor-plugin/marketplace.json",
];
export const pluginPaths = [
  ".codex-plugin/plugin.json",
  ".claude-plugin/plugin.json",
  ".cursor-plugin/plugin.json",
];
export type Source =
  | { source: "local"; path: string }
  | {
      source: "git" | "git-subdir";
      url: string;
      path?: string;
      ref?: string;
      sha?: string;
    }
  | { source: "npm"; package: string; version?: string; registry?: string };
export interface MarketSource {
  source_type: "local" | "git";
  source: string;
  ref?: string | null;
  sparse_paths?: string[] | null;
  auto_update?: boolean | null;
}
export interface ExtensionConfig {
  plugins?: Record<string, { enabled?: boolean | null }> | null;
  marketplaces?: Record<string, MarketSource> | null;
}
export interface PluginEntry {
  name: string;
  marketplaceName: string;
  pluginId: string;
  source: Source;
  manifest?: Dict;
  fallback: Dict;
  installPolicy: "AVAILABLE" | "NOT_AVAILABLE" | "INSTALLED_BY_DEFAULT";
  authPolicy: "ON_USE" | "ON_INSTALL";
}
export interface Market {
  root: string;
  path: string;
  name: string;
  displayName?: string;
  source?: MarketSource;
  plugins: PluginEntry[];
}
export function segment(
  value: unknown,
  kind: "plugin" | "marketplace" | "version" = "marketplace",
) {
  const text = string(value, kind);
  const pattern =
    kind === "plugin"
      ? /^[\w-]+(?:\.[\w-]+)*$/
      : kind === "version"
        ? /^[\w.+-]+$/
        : /^[\w-]+$/;
  if (!pattern.test(text) || text === "." || text === ".." || text.length > 255)
    throw Error("invalid " + kind + " name");
  return text;
}
export function selection(input: string, marketplace?: string) {
  const [name, explicit, ...rest] = input.split("@");
  if (!explicit && !marketplace)
    throw Error(
      "plugin requires --marketplace unless passed as <plugin>@<marketplace>",
    );
  if (rest.length || explicit === "") throw Error("invalid plugin id");
  if (explicit && marketplace && explicit !== marketplace)
    throw Error(
      "plugin id `" +
        input +
        "` belongs to marketplace `" +
        explicit +
        "`, but --marketplace specified `" +
        marketplace +
        "`",
    );
  const marketplaceName = segment(explicit ?? marketplace);
  return {
    pluginId: segment(name, "plugin") + "@" + marketplaceName,
    name: name!,
    marketplaceName,
  };
}
export function inside(root: string, path: string) {
  const rel = relative(root, path);
  return rel !== ".." && !rel.startsWith("../") && !isAbsolute(rel);
}
export function under(root: string, raw: unknown) {
  const part = string(raw, "relative path");
  if (
    !part ||
    isAbsolute(part) ||
    /[\\\0\r\n]/.test(part) ||
    part.split("/").includes("..")
  )
    throw Error("source path must stay within its root");
  const path = resolve(root, part);
  if (!inside(root, path)) throw Error("source path must stay within its root");
  return path;
}
export async function directory(path: string) {
  if (
    !(await lstat(path).catch(() => null))?.isDirectory() ||
    (await realpath(path)) !== path
  )
    throw Error("expected a directory without symbolic links: " + path);
  return path;
}
export async function readJson(root: string, filename: string) {
  const path = under(root, filename);
  const status = await lstat(path).catch((e: NodeJS.ErrnoException) => {
    if (e.code !== "ENOENT") throw e;
  });
  if (!status) return;
  if (
    !status.isFile() ||
    status.size > 4 * 1024 * 1024 ||
    (await realpath(path)) !== path
  )
    throw Error("invalid plugin file " + path);
  const fd = await open(
    path,
    constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
  );
  try {
    const opened = await fd.stat();
    if (
      !opened.isFile() ||
      opened.ino !== status.ino ||
      opened.dev !== status.dev ||
      (await realpath("/proc/self/fd/" + fd.fd)) !== path
    )
      throw Error("invalid plugin file " + path);
    if (opened.size > 4 * 1024 * 1024) throw Error("plugin file is too large");
    const buffer = Buffer.alloc(opened.size + 1);
    const { bytesRead } = await fd.read(buffer);
    if (bytesRead !== opened.size)
      throw Error("plugin file changed during read");
    const parsed = JSON.parse(buffer.toString("utf8", 0, bytesRead));
    return object(parsed);
  } finally {
    await fd.close();
  }
}
export async function manifest(root: string) {
  for (const name of pluginPaths) {
    const data = await readJson(root, name);
    if (data) return data;
  }
}
const optional = (v: unknown) =>
  typeof v === "string" ? v.trim() || undefined : undefined;
export function gitUrl(raw: string) {
  let value = raw.trim().replace(/\/+$/, "");
  if (/^[a-z\d_.-]+\/[a-z\d_.-]+$/i.test(value))
    value = "https://github.com/" + value;
  if (value.startsWith("https://github.com/") && !value.endsWith(".git"))
    value += ".git";
  if (/^git@[\w.-]+:[\w./-]+$/.test(value)) return value;
  if (/[\s\\\0]/.test(value) || !/^https?:\/\/|^ssh:\/\//i.test(value))
    throw Error("invalid Git source");
  const url = new URL(value);
  if (
    !url.host ||
    url.password ||
    url.search ||
    url.hash ||
    (url.username && url.protocol !== "ssh:")
  )
    throw Error("use Git credential configuration for this marketplace");
  return value;
}
function sourceOf(root: string, input: unknown): Source | undefined {
  const raw =
    typeof input === "string"
      ? { source: "local", path: input }
      : object(input);
  const version = optional(raw.version);
  switch (raw.source) {
    case "local":
      return { source: "local", path: under(root, raw.path) };
    case "url":
    case "github":
    case "git":
    case "git-subdir": {
      const value = string(raw.url ?? raw.repo);
      const url = value.startsWith("./") ? under(root, value) : gitUrl(value);
      const path = optional(raw.path);
      if (path) under(root, path);
      if (!path && raw.source === "git-subdir")
        throw Error("missing Git subdirectory");
      return {
        source: path ? "git-subdir" : "git",
        url,
        path,
        ref: optional(raw.ref),
        sha: optional(raw.sha),
      };
    }
    case "npm": {
      const pkg = string(raw.package);
      if (
        !/^(?:@[\w-][.\w-]*\/)?[\w-][.\w-]*$/.test(pkg) ||
        (version && !/^[a-zA-Z0-9._+*~^<>=| -]+$/.test(version))
      )
        throw Error("invalid npm registry selector");
      const registry = optional(raw.registry);
      if (registry) {
        const url = new URL(registry);
        if (
          url.protocol !== "https:" ||
          url.password ||
          url.username ||
          url.search ||
          url.hash
        )
          throw Error("invalid npm registry");
      }
      return { source: "npm", package: pkg, version, registry };
    }
  }
}
export async function readMarket(
  root: string,
  source?: MarketSource,
): Promise<Market> {
  await directory(root);
  for (const file of marketplacePaths) {
    const data = await readJson(root, file);
    if (!data) continue;
    const name = segment(data.name);
    if (!Array.isArray(data.plugins) || data.plugins.length > 10000)
      throw Error("invalid marketplace plugin list");
    const market: Market = {
      path: join(root, file),
      root,
      source,
      name,
      displayName: record(data.interface)
        ? optional(data.interface.displayName)
        : undefined,
      plugins: [],
    };
    const seen = new Set<string>();
    for (const raw of data.plugins) {
      if (!record(raw)) continue;
      const plugin = segment(raw.name, "plugin");
      if (seen.has(plugin)) continue;
      const src = sourceOf(root, raw.source);
      if (!src) continue;
      seen.add(plugin);
      const policy = record(raw.policy) ? raw.policy : {};
      const install = policy.installation;
      const { source: _, policy: __, ...fallback } = raw;
      const info =
        src.source === "local" ? await manifest(src.path) : undefined;
      market.plugins.push({
        ...selection(plugin, name),
        source: src,
        manifest: info,
        fallback,
        installPolicy:
          install === "NOT_AVAILABLE" || install === "INSTALLED_BY_DEFAULT"
            ? install
            : "AVAILABLE",
        authPolicy:
          policy.authentication === "ON_USE" ? "ON_USE" : "ON_INSTALL",
      });
    }
    return market;
  }
  throw Error("marketplace root does not contain a supported manifest");
}
function compareVersion(a: string, b: string) {
  const pattern = /^(\d+)\.(\d+)\.(\d+)(?:-([\w.-]+))?(?:\+[\w.-]+)?$/;
  const left = pattern.exec(a),
    right = pattern.exec(b);
  if (left && right) {
    for (const n of [1, 2, 3]) {
      const delta = BigInt(left[n]!) - BigInt(right[n]!);
      if (delta !== 0n) return delta > 0n ? 1 : -1;
    }
    if (!left[4] !== !right[4]) return left[4] ? -1 : 1;
    if (left[4] && right[4]) {
      const l = left[4].split("."),
        r = right[4].split(".");
      for (let i = 0; i < Math.max(l.length, r.length); i++) {
        const x = l[i],
          y = r[i];
        if (x === y) continue;
        if (!x || !y) return x ? 1 : -1;
        const digit = /^\d+$/;
        if (digit.test(x) && digit.test(y))
          return BigInt(x) > BigInt(y) ? 1 : -1;
        if (digit.test(x) !== digit.test(y)) return digit.test(x) ? -1 : 1;
        return x > y ? 1 : -1;
      }
    }
  }
  return a === b ? 0 : a > b ? 1 : -1;
}
export function cacheBase(home: string, id: string) {
  const { name, marketplaceName } = selection(id);
  return join(home, "plugins", "cache", marketplaceName, name);
}
export async function activeVersion(home: string, id: string) {
  const base = cacheBase(home, id);
  if (!(await directory(base).catch(() => false))) return;
  const versions = (await readdir(base, { withFileTypes: true }))
    .filter((f) => f.isDirectory() && /^[\w.+-]+$/.test(f.name))
    .map((f) => f.name);
  return versions.includes("local")
    ? "local"
    : versions.sort(compareVersion).at(-1);
}
