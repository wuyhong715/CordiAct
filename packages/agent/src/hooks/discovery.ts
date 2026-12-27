// Adapted from OpenAI Codex rust-v0.180.0 hooks/src/engine/{discovery,
// plugin_fingerprint,plugin_trust,matcher}.rs and config/src/fingerprint.rs.
import { createHash } from "node:crypto";
import { constants } from "node:fs";
import { lstat, open, readdir, realpath } from "node:fs/promises";
import { basename, join, relative } from "node:path";
import type { HookEventName } from "@codex-v2/HookEventName";
import type { HookMetadata } from "@codex-v2/HookMetadata";
import { record, errorText, type Dict, type Settings } from "../types.ts";
import { projectPath } from "../loop/context.ts";
import { readJson } from "../market/manifest.ts";
import type { Package } from "../market/activation.ts";

export const events = [
  "PreModelRequest",
  "PostModelRequest",
  "PreToolUse",
  "PermissionRequest",
  "PostToolUse",
  "PreCompact",
  "PostCompact",
  "SessionStart",
  "SessionEnd",
  "UserPromptSubmit",
  "SubagentStart",
  "SubagentStop",
  "Stop",
  "Interrupt",
] as const;
export type Event = (typeof events)[number];
const acceptsMatcher = new Set<Event>([
  "PreToolUse",
  "PermissionRequest",
  "PostToolUse",
  "PreCompact",
  "PostCompact",
  "SessionStart",
  "SessionEnd",
  "SubagentStart",
  "SubagentStop",
]);
export const snake = (event: Event) =>
  event[0]!.toLowerCase() +
  event.slice(1).replace(/[A-Z]/g, (s) => "_" + s.toLowerCase());
type Wire<T> = T extends bigint ? number : T;
type Metadata<T> = T extends object ? { [K in keyof T]: Wire<T[K]> } : never;
export interface Handler {
  meta: Metadata<HookMetadata>;
  event: Event;
  config: Dict;
  pkg?: Package;
}
interface HookSource {
  source: "user" | "plugin" | "project";
  path: string;
  prefix: string;
  config: Dict;
  pkg?: Package;
  bundle?: string;
}
function canonical(v: unknown): string {
  if (Array.isArray(v)) return "[" + v.map(canonical).join(",") + "]";
  if (record(v))
    return (
      "{" +
      Object.keys(v)
        .sort((a, b) => Buffer.compare(Buffer.from(a), Buffer.from(b)))
        .filter((k) => v[k] != null)
        .map((k) => JSON.stringify(k) + ":" + canonical(v[k]))
        .join(",") +
      "}"
    );
  return JSON.stringify(v);
}
export function declaration(
  event: Event,
  matcher: string | null,
  handler: Dict,
) {
  const bytes = canonical({
    event_name: snake(event),
    matcher,
    hooks: [handler],
  });
  return "sha256:" + createHash("sha256").update(bytes).digest("hex");
}
export async function bundleHash(root: string, signal?: AbortSignal) {
  const hash = createHash("sha256").update("codex-plugin-bundle-v1");
  const number = (n: number) => {
    const b = Buffer.alloc(8);
    b.writeBigUInt64LE(BigInt(n));
    hash.update(b);
  };
  const stack = [root];
  let count = 0,
    size = 0;
  const buffer = Buffer.alloc(65536);
  while (stack.length) {
    signal?.throwIfAborted();
    const path = stack.pop()!;
    if (/^(?:__pycache__|\.venv)$|\.(?:pyc|egg-info)$/.test(basename(path)))
      continue;
    if (++count > 16384 || (await realpath(path)) !== path)
      throw Error("invalid plugin directory");
    const name = Buffer.from(relative(root, path));
    number(name.length);
    hash.update(name);
    const info = await lstat(path);
    if (info.isDirectory()) {
      hash.update("directory");
      const files = await readdir(path, { encoding: "buffer" });
      for (const file of files.sort(Buffer.compare).reverse()) {
        const s = file.toString();
        if (!Buffer.from(s).equals(file))
          throw Error("invalid plugin file name");
        stack.push(join(path, s));
      }
    } else {
      if (!info.isFile() || (size += info.size) > 128 * 1024 * 1024)
        throw Error("invalid plugin file");
      hash.update("file");
      number(info.size);
      const fd = await open(
        path,
        constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
      );
      try {
        const opened = await fd.stat();
        if (
          !opened.isFile() ||
          opened.dev !== info.dev ||
          opened.ino !== info.ino ||
          (await realpath("/proc/self/fd/" + fd.fd)) !== path
        )
          throw Error("plugin changed");
        let total = 0;
        while (total <= info.size) {
          signal?.throwIfAborted();
          const { bytesRead } = await fd.read(buffer);
          if (!bytesRead) break;
          hash.update(buffer.subarray(0, bytesRead));
          total += bytesRead;
        }
        if (total !== info.size) throw Error("plugin file changed");
      } finally {
        await fd.close();
      }
    }
  }
  return "sha256:" + hash.digest("hex");
}
export function pluginEnv(root: string) {
  return { CLAUDE_PLUGIN_ROOT: root, CODEX_PLUGIN_ROOT: root };
}
function eventName(event: Event) {
  return (event[0]!.toLowerCase() + event.slice(1)) as HookEventName;
}
export function declarations(config: Dict) {
  const handlers = [];
  for (const event of events) {
    const groups = config[event];
    if (!Array.isArray(groups)) continue;
    for (const [i, group] of groups.entries()) {
      if (!record(group) || !Array.isArray(group.hooks)) continue;
      const matcher =
        acceptsMatcher.has(event) && typeof group.matcher === "string"
          ? group.matcher
          : null;
      for (const [j, handler] of group.hooks.entries()) {
        if (!record(handler)) continue;
        handlers.push({
          event,
          eventName: eventName(event),
          suffix: snake(event) + ":" + i + ":" + j,
          matcher,
          handler,
        });
      }
    }
  }
  return handlers;
}
function collect(
  source: HookSource,
  states: Dict,
  entries: Handler[],
  warnings: string[],
) {
  for (const { event, eventName, suffix, matcher, handler: h } of declarations(
    source.config,
  )) {
    const key = source.prefix + ":" + suffix;
    const state = record(states[key]) ? states[key] : {};
    const ending = event === "SessionEnd" || event === "Interrupt";
    const timeout =
      typeof h.timeout === "number" && Number.isSafeInteger(h.timeout)
        ? h.timeout
        : ending
          ? 1
          : 600;
    const timeoutSec = Math.min(
      ending ? 3 : Number.MAX_SAFE_INTEGER,
      Math.max(1, timeout),
    );
    const statusMessage =
      typeof h.statusMessage === "string" ? h.statusMessage : null;
    const acceptsContext = [
      "SessionStart",
      "UserPromptSubmit",
      "PreToolUse",
      "PostToolUse",
      "SubagentStart",
    ].includes(event);
    let additionalContextLimit =
      acceptsContext &&
      typeof h.additionalContextLimit === "number" &&
      Number.isSafeInteger(h.additionalContextLimit) &&
      h.additionalContextLimit >= 0
        ? h.additionalContextLimit
        : null;
    if (
      h.type === "mcp_tool" &&
      additionalContextLimit != null &&
      (additionalContextLimit === 0 || additionalContextLimit > 10000)
    )
      additionalContextLimit = 10000;
    const normalized: Dict = {
      type: h.type,
      timeout: timeoutSec,
      statusMessage,
    };
    if (h.onFailure === "block" || h.onFailure === "continue")
      normalized.onFailure = h.onFailure;
    if (h.includeWorkspaceRoots === true)
      normalized.includeWorkspaceRoots = true;
    if (additionalContextLimit != null && additionalContextLimit !== 2500)
      normalized.additionalContextLimit = additionalContextLimit;
    let definition;
    if (
      h.type === "command" &&
      typeof h.command === "string" &&
      h.command.trim()
    ) {
      normalized.command = h.command;
      normalized.async = h.async === true;
      const command = source.pkg
        ? h.command.replace(
            /\$\{(?:CODEX|CLAUDE)_PLUGIN_ROOT\}/g,
            () => source.pkg!.root,
          )
        : h.command;
      definition = {
        handlerType: "command" as const,
        command,
        async: h.async === true && event !== "SessionEnd",
      };
    } else if (
      h.type === "mcp_tool" &&
      typeof h.server === "string" &&
      typeof h.tool === "string" &&
      event !== "SessionEnd"
    ) {
      normalized.server = h.server;
      normalized.tool = h.tool;
      normalized.input = record(h.input) ? h.input : {};
      definition = {
        handlerType: "mcpTool" as const,
        server: h.server,
        tool: h.tool,
      };
    } else {
      warnings.push(
        "skipping unsupported " + event + " hook in " + source.path,
      );
      continue;
    }
    const hash = declaration(event, matcher, normalized);
    const currentHash = source.bundle ? hash + "/" + source.bundle : hash;
    const approved = source.bundle
      ? (state.trusted_hash === hash &&
          state.trusted_content_hash === source.bundle) ||
        (!state.trusted_content_hash && state.trusted_hash === currentHash)
      : state.trusted_hash === hash;
    entries.push({
      event,
      config: normalized,
      pkg: source.pkg,
      meta: {
        key,
        eventName,
        ...definition,
        matcher,
        timeoutSec,
        statusMessage,
        additionalContextLimit,
        sourcePath: source.path,
        source: source.source,
        pluginId: source.pkg?.id ?? null,
        environmentId: null,
        displayOrder: entries.length,
        enabled: state.enabled !== false,
        isManaged: false,
        currentHash,
        trustStatus: approved
          ? "trusted"
          : state.trusted_hash
            ? "modified"
            : "untrusted",
      },
    });
  }
}
export async function discover(c: Settings, signal?: AbortSignal) {
  const handlers: Handler[] = [],
    warnings: string[] = [],
    errors: { path: string; message: string }[] = [];
  const outcome = { handlers, warnings, errors };
  if (c.features?.hooks === false || c.ignoreUserConfig) return outcome;
  const states = record(c.hookConfig?.state) ? c.hookConfig.state : {};
  async function file(root: string, source: "user" | "project") {
    const path = join(root, "hooks.json");
    try {
      const data = await readJson(root, "hooks.json");
      if (record(data?.hooks))
        collect(
          { path, source, prefix: path, config: data.hooks },
          states,
          handlers,
          warnings,
        );
    } catch (e) {
      warnings.push("failed to load " + path + ": " + errorText(e));
    }
  }
  await file(c.home, "user");
  if (c.hookConfig && declarations(c.hookConfig).length) {
    const path = join(c.home, "config.toml");
    if (handlers.length)
      warnings.push(
        "loading hooks from both " +
          join(c.home, "hooks.json") +
          " and " +
          path +
          "; prefer a single representation for this layer",
      );
    collect(
      { path, source: "user", prefix: path, config: c.hookConfig },
      states,
      handlers,
      warnings,
    );
  }
  if (c.trusted)
    for (const folder of await projectPath(c.root))
      await file(join(folder, ".codex"), "project");
  for (const pkg of c.packages ?? []) {
    if (c.disabledPluginIds?.includes(pkg.id) || !pkg.hooks) continue;
    const file = pkg.hookFile ?? "hooks/hooks.json";
    const path = join(pkg.root, file);
    try {
      const bundle = await bundleHash(pkg.root, signal);
      // Read the declaration from the inspected version, even after an
      // in-place package replacement in an already running editor.
      const raw = await readJson(pkg.root, file);
      const definition = file.endsWith("/plugin.json") ? raw?.hooks : raw;
      if (!record(definition)) continue;
      const config = record(definition.hooks) ? definition.hooks : definition;
      collect(
        {
          path,
          source: "plugin",
          prefix: pkg.id + ":" + file,
          config,
          pkg,
          bundle,
        },
        states,
        handlers,
        warnings,
      );
    } catch (e) {
      signal?.throwIfAborted();
      warnings.push("skipping plugin hook in " + path + ": " + errorText(e));
    }
  }
  return outcome;
}
export async function hookList(c: Settings, signal?: AbortSignal) {
  const { handlers, warnings, errors } = await discover(c, signal);
  return { cwd: c.root, hooks: handlers.map((h) => h.meta), warnings, errors };
}
