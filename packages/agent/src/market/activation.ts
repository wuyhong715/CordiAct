// Port of OpenAI Codex rust-v0.180.0 core-plugins/src/loader.rs. Marketplace
// packages are declarative. Never import package JavaScript as a TS extension.
import { join, relative } from "node:path";
import { record, type Dict, type Settings } from "../types.ts";
import type { Requests } from "../system.ts";
import {
  activeVersion,
  cacheBase,
  directory,
  manifest,
  readJson,
  selection,
  under,
  type ExtensionConfig,
} from "./manifest.ts";
import { pluginEnabled } from "./catalog.ts";

export interface Package {
  id: string;
  name: string;
  version: string;
  root: string;
  skills: string[];
  servers: string[];
  hooks?: Dict;
  hookFile?: string;
}
export async function capabilities(root: string, info: Dict) {
  const dirs =
    typeof info.skills === "string"
      ? [info.skills]
      : Array.isArray(info.skills) && info.skills.length
        ? info.skills
        : ["skills"];
  const skills: string[] = [];
  for (const part of dirs) {
    const path = under(root, part);
    if (await directory(path).catch(() => false)) skills.push(path);
  }
  const raw = info.mcpServers;
  const mcp = record(raw)
    ? raw
    : await readJson(root, typeof raw === "string" ? raw : ".mcp.json");
  const entries = record(mcp?.mcpServers) ? mcp.mcpServers : (mcp ?? {});
  const servers: Dict = Object.create(null);
  const substitute = (s: string) =>
    s.replace(/\$\{(?:CLAUDE|CODEX)_PLUGIN_ROOT\}/g, () => root);
  const env = (input: unknown) =>
    record(input)
      ? Object.fromEntries(
          Object.entries(input)
            .filter(([, v]) => typeof v === "string")
            .map(([k, v]) => [k, substitute(String(v))]),
        )
      : undefined;
  for (const [name, entry] of Object.entries(entries)) {
    if (!/^[\w-]{1,64}$/.test(name) || !record(entry)) continue;
    if (
      typeof entry.command === "string" &&
      (entry.type == null || entry.type === "stdio")
    ) {
      servers[name] = {
        command: substitute(entry.command),
        args:
          Array.isArray(entry.args) &&
          entry.args.every((v) => typeof v === "string")
            ? entry.args.map(substitute)
            : [],
        env: env(entry.env),
        cwd: typeof entry.cwd === "string" ? substitute(entry.cwd) : undefined,
      };
    } else if (
      typeof entry.url === "string" &&
      (entry.type == null ||
        entry.type === "http" ||
        entry.type === "streamable_http")
    ) {
      servers[name] = {
        url: entry.url,
        http_headers: env(entry.headers ?? entry.http_headers),
        bearer_token_env_var: entry.bearer_token_env_var,
      };
    }
  }
  const hooks = record(info.hooks)
    ? info.hooks
    : await readJson(
        root,
        typeof info.hooks === "string" ? info.hooks : "hooks/hooks.json",
      );
  const hookFile =
    typeof info.hooks === "string"
      ? relative(root, under(root, info.hooks))
      : record(info.hooks)
        ? ".codex-plugin/plugin.json"
        : "hooks/hooks.json";
  return { skills: [...new Set(skills)].sort(), servers, hooks, hookFile };
}
export async function activate(
  system: Requests,
  c: Settings & { extensionConfig?: ExtensionConfig },
  signal?: AbortSignal,
) {
  const config = c.extensionConfig;
  delete c.extensionConfig;
  if (!config?.plugins || c.features?.plugins === false) return;
  const servers: Dict = Object.create(null);
  const occupied = new Set((c.mcp_servers ?? []).map((s) => s.name));
  c.packages = [];
  for (const id of Object.keys(config.plugins).sort()) {
    if (id === "_default" || !pluginEnabled(config, id)) continue;
    signal?.throwIfAborted();
    try {
      const { name } = selection(id);
      const version = await activeVersion(c.home, id);
      if (!version) continue;
      const root = join(cacheBase(c.home, id), version);
      const info = await manifest(root);
      if (!info || info.name !== name) continue;
      const features = await capabilities(root, info);
      const names: string[] = [];
      for (const [key, spec] of Object.entries(features.servers)) {
        if (occupied.has(key)) continue;
        occupied.add(key);
        names.push(key);
        servers[key] = spec;
      }
      c.packages.push({
        id,
        name,
        version,
        root,
        skills: features.skills,
        servers: names,
        hooks: features.hooks,
        hookFile: features.hookFile,
      });
    } catch {
      // A missing, damaged or removed package does not disable the other packages.
    }
  }
  if (Object.keys(servers).length)
    c.mcp_servers = await system.call("mcp/configurePlugins", servers, signal);
}
