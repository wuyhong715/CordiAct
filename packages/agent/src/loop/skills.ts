// Local filesystem subset of OpenAI Codex 0.180.0 ext/skills/src/{loader,
// selection,invocation,render}.rs and config/src/skills_config.rs (Apache-2.0).
import { constants } from "node:fs";
import { lstat, open, readdir, realpath } from "node:fs/promises";
import { join, resolve } from "node:path";
import { parse } from "yaml";
import { record } from "../types.ts";
import type { SkillInterface } from "@codex-v2/SkillInterface";
import { bundledBody, installBundled } from "./system-skills.ts";
import type { Settings, SkillSelection, Content } from "../types.ts";

type Display = { [K in keyof SkillInterface]-?: string | null };
export interface Skill extends SkillSelection {
  description: string;
  enabled: boolean;
  pluginId?: string;
  scope: "repo" | "user" | "system";
  shortDescription?: string;
  interface?: Display;
  explicitOnly?: boolean;
}

function enabled(c: Settings, skill: SkillSelection) {
  let value = true;
  for (const row of c.skills?.config ?? []) {
    if (
      (row.path && row.path === skill.path) ||
      (!row.path && row.name === skill.name)
    )
      value = row.enabled;
  }
  return value;
}

// Reject symlink traversal and non-regular files, including a parent replaced
// between discovery and selection. Never open the caller's input path.
async function bounded(path: string, bytes: number) {
  if ((await realpath(path).catch(() => null)) !== path) return;
  const handle = await open(
    path,
    constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
  ).catch(() => null);
  if (!handle) return;
  try {
    const stat = await handle.stat();
    if (
      !stat.isFile() ||
      (await realpath("/proc/self/fd/" + handle.fd).catch(() => null)) !== path
    )
      return;
    const buffer = Buffer.alloc(Math.min(stat.size, bytes));
    const { bytesRead } = await handle.read(buffer, 0, buffer.length, 0);
    // Avoid emitting a partial UTF-8 code point at the byte limit.
    return new TextDecoder().decode(buffer.subarray(0, bytesRead), {
      stream: stat.size > bytesRead,
    });
  } finally {
    await handle.close();
  }
}

async function readMetadata(dir: string) {
  const body = await bounded(join(dir, "agents", "openai.yaml"), 32768);
  if (!body) return {};
  try {
    const v = parse(body, { maxAliasCount: 0 });
    if (!record(v)) return {};
    const explicitOnly =
      record(v.policy) && v.policy.allow_implicit_invocation === false
        ? true
        : undefined;
    if (!record(v.interface)) return { explicitOnly };
    const ui = v.interface;
    const field = (key: string) =>
      typeof ui[key] === "string" ? ui[key] : null;
    function icon(key: string) {
      const path = field(key);
      if (!path) return null;
      const target = resolve(dir, path);
      return target.startsWith(dir + "/") ? target : null;
    }
    return {
      explicitOnly,
      interface: {
        displayName: field("display_name"),
        shortDescription: field("short_description"),
        iconSmall: icon("icon_small"),
        iconLarge: icon("icon_large"),
        iconSmallUrl: null,
        iconLargeUrl: null,
        brandColor: field("brand_color"),
        defaultPrompt: field("default_prompt"),
      } satisfies Display,
    };
  } catch {
    return {};
  }
}

export async function skills(
  c: Settings,
  dirs: string[],
  includeDisabled = false,
  onlyPlugin?: string,
) {
  const rows: Skill[] = [];
  const seen = new Set<string>();
  const byName = new Set<string>();
  const roots: Array<{
    path: string;
    scope: Skill["scope"];
    pluginId?: string;
  }> = [
    ...dirs.toReversed().map((d) => ({
      path: join(d, ".agents", "skills"),
      scope: "repo" as const,
    })),
    { path: join(c.home, "skills"), scope: "user" },
    ...(process.env.HOME
      ? [
          {
            path: join(process.env.HOME, ".agents", "skills"),
            scope: "user" as const,
          },
        ]
      : []),
  ];
  if (onlyPlugin) roots.length = 0;
  if (!onlyPlugin && c.skills?.bundled?.enabled !== false) {
    const bundled = await installBundled(c.home);
    if (bundled) roots.push({ path: bundled, scope: "system" });
  }
  for (const pkg of c.packages ?? []) {
    if (
      (onlyPlugin && pkg.id !== onlyPlugin) ||
      c.disabledPluginIds?.includes(pkg.id)
    )
      continue;
    for (const path of pkg.skills)
      roots.push({ path, scope: "user", pluginId: pkg.id });
  }
  for (const { path: root, scope, pluginId } of roots) {
    if (
      seen.has(root) ||
      !(await lstat(root).catch(() => null))?.isDirectory() ||
      (await realpath(root).catch(() => null)) !== root
    )
      continue;
    seen.add(root);
    const queue = [{ dir: root, depth: 0 }];
    for (let i = 0; i < queue.length && i < 1024; i++) {
      const { dir, depth } = queue[i]!;
      const entries = await readdir(dir, { withFileTypes: true }).catch(
        () => [],
      );
      if (
        (depth || pluginId) &&
        entries.some((entry) => entry.name === "SKILL.md" && entry.isFile())
      ) {
        const path = join(dir, "SKILL.md");
        const raw =
          scope === "system"
            ? await bundledBody(root, path.slice(root.length + 1))
            : await bounded(path, 16384);
        const header = raw?.match(
          /^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/,
        )?.[1];
        if (!header) continue;
        try {
          const { name, description, metadata } = parse(header, {
            maxAliasCount: 0,
          });
          if (scope === "system" && name === "match-settings-to-the-task")
            continue;
          if (
            typeof name !== "string" ||
            !/^[\w.-]{1,100}$/.test(name) ||
            typeof description !== "string" ||
            !description.trim()
          )
            continue;
          const qualified = pluginId
            ? pluginId.split("@")[0] + ":" + name
            : name;
          const active = enabled(c, { name: qualified, path });
          if (!includeDisabled && (!active || byName.has(qualified))) continue;
          byName.add(qualified);
          rows.push({
            name: qualified,
            pluginId,
            description: description.trim().replace(/\s+/g, " "),
            shortDescription:
              typeof metadata?.["short-description"] === "string"
                ? metadata["short-description"]
                : undefined,
            ...(await readMetadata(dir)),
            path,
            scope,
            enabled: active,
          });
          if (rows.length >= 256) return rows;
        } catch {
          // Invalid frontmatter is never an instruction.
        }
        continue;
      }
      if (depth >= 6) continue;
      for (const entry of entries.sort((a, b) =>
        a.name.localeCompare(b.name),
      )) {
        if (queue.length >= 1024) break;
        if (entry.isDirectory() && !entry.name.startsWith("."))
          queue.push({ dir: join(dir, entry.name), depth: depth + 1 });
      }
    }
  }
  return rows;
}

// skills/src/mentions.rs. A linked app/plugin or a stale skill link must
// never fall through to a same-named local skill. Generated questions are
// not editable user input, and common shell variables are not skill calls.
const environmentNames = new Set(
  "PATH HOME USER SHELL PWD TMPDIR TEMP TMP LANG TERM XDG_CONFIG_HOME".split(
    " ",
  ),
);
function mentions(input: Content[]) {
  const names = new Set<string>();
  const paths = new Set<string>();
  for (const part of input) {
    if (part.type !== "input_text") continue;
    const sections = part.text.split(
      /^> Re: [^\n]*(?:\n>(?: [^\n]*|\r?(?=\n|$)))*/gm,
    );
    for (const section of sections) {
      for (const match of section.matchAll(
        /\[\$([\w:-]+)\][ \t\r\n\f]*\(([^)]+)\)|\$([\w:-]+)/g,
      )) {
        const name = (match[1] ?? match[3])!;
        if (environmentNames.has(name.toUpperCase())) continue;
        const path = match[2]?.trim();
        if (!path) names.add(name);
        else if (
          path.startsWith("skill://") ||
          /(?:^|[\\/])SKILL\.md$/i.test(path)
        )
          paths.add(path.replace(/^skill:\/\//, ""));
      }
    }
  }
  return { names, paths };
}
export async function skillBodies(
  c: Settings,
  input: Content[],
  explicit: SkillSelection[],
  directories: () => Promise<string[]>,
) {
  const { names, paths } = mentions(input);
  if (!names.size && !paths.size && !explicit.length) return [];
  const available = (await skills(c, await directories(), true)).filter(
    (s) => s.enabled,
  );
  const chosen = new Set<Skill>();
  for (const row of explicit) {
    const selected = available.find(
      (s) => s.name === row.name && s.path === row.path,
    );
    if (!selected)
      throw Error(
        "skill is disabled, unavailable or outside trusted skill roots",
      );
    chosen.add(selected);
  }
  for (const path of paths) {
    const selected = available.find((s) => s.path === path);
    if (selected) chosen.add(selected);
  }
  for (const name of names) {
    const selected = available.find((s) => s.name === name);
    if (selected && ![...chosen].some((row) => row.name === name))
      chosen.add(selected);
  }
  const result: string[] = [];
  for (const { name, path } of chosen) {
    const systemRoot = join(c.home, "skills", ".system");
    const contents = path.startsWith(systemRoot + "/")
      ? await bundledBody(systemRoot, path.slice(systemRoot.length + 1))
      : await bounded(path, 8000);
    if (!contents) throw Error("skill disappeared during selection: " + name);
    result.push(
      [
        "<skill>",
        "<name>" + name + "</name>",
        "<path>" + path + "</path>",
        contents,
        "</skill>",
      ].join("\n"),
    );
  }
  return result;
}

// Port ext/skills/src/render.rs for local file locators. Costs include the
// final newline. Reserve room for names and paths before allocating each
// description a Unicode scalar at a time, in catalog order.
export function skillLines(
  entries: Skill[],
  contextWindow: number,
  maxContextTokens?: number,
) {
  const tokens =
    maxContextTokens === undefined
      ? Math.max(1, Math.floor(contextWindow * 0.02))
      : Math.min(10000, maxContextTokens);
  const cost = (bytes: number) => Math.ceil(bytes / 4);
  const lines = entries.map(({ name, path, description }) => {
    const label = "- " + name + ":";
    const locator = " (file: " + path + ")";
    const minimum = Buffer.byteLength(label + locator + "\n");
    const chars = Array.from(description);
    if (chars.length > 1024) chars.splice(1021, Infinity, ".", ".", ".");
    const text = chars;
    return { label, locator, minimum, bytes: minimum, text, used: 0 };
  });
  const base = lines.reduce((total, line) => total + cost(line.minimum), 0);
  if (base > tokens) {
    let remaining = tokens;
    return lines.flatMap(({ label, locator, minimum }) => {
      const size = cost(minimum);
      if (size > remaining) return [];
      remaining -= size;
      return [label + locator];
    });
  }
  const full = lines.reduce(
    (total, line) =>
      total +
      cost(
        line.minimum +
          (line.text.length ? 1 + Buffer.byteLength(line.text.join("")) : 0),
      ),
    0,
  );
  if (full <= tokens) {
    for (const line of lines) line.used = line.text.length;
  } else {
    let remaining = tokens - base;
    let changed = true;
    while (changed) {
      changed = false;
      for (const line of lines) {
        const next = line.text[line.used];
        if (next === undefined) continue;
        const bytes =
          line.bytes + (line.used === 0 ? 1 : 0) + Buffer.byteLength(next);
        const delta = cost(bytes) - cost(line.bytes);
        if (delta > remaining) continue;
        line.bytes = bytes;
        line.used++;
        remaining -= delta;
        changed = true;
      }
    }
  }
  return lines.map(
    ({ label, locator, used, text }) =>
      label + (used ? " " + text.slice(0, used).join("") : "") + locator,
  );
}
