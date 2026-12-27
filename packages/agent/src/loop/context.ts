// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/agents_md.rs
// and codex-rs/ext/skills/src/catalog_prompt.rs (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { constants } from "node:fs";
import { lstat, open, readdir } from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import { parse } from "yaml";
import { prompt, type Model } from "../assets.ts";
import type { Content, InputItem, SessionOptions, Settings } from "../types.ts";

export const text = (value: string): Content => ({
  type: "input_text",
  text: value,
});
export function message(
  role: "user" | "developer",
  ...content: Content[]
): InputItem {
  return { type: "message", id: "msg_" + randomUUIDv7(), role, content };
}
const xml = (value: string) =>
  value
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;");

export async function projectPath(root: string): Promise<string[]> {
  let at = root;
  const dirs = [root];
  for (;;) {
    if (await lstat(join(at, ".git")).catch(() => false)) return dirs.reverse();
    if (dirname(at) === at) return [root];
    at = dirname(at);
    dirs.push(at);
  }
}
async function prefix(path: string, count: number): Promise<string> {
  const file = await open(
    path,
    constants.O_RDONLY | constants.O_NONBLOCK | constants.O_NOFOLLOW,
  ).catch(() => null);
  if (!file) return "";
  try {
    if (!(await file.stat()).isFile()) return "";
    const buffer = Buffer.alloc(count);
    const { bytesRead } = await file.read(buffer, 0, count, 0);
    return buffer.toString("utf8", 0, bytesRead).trim();
  } finally {
    await file.close();
  }
}

export async function instructions(
  settings: Settings,
  dirs: string[],
): Promise<string> {
  const standard = ["AGENTS.override.md", "AGENTS.md"];
  const fallback = (settings.project_doc_fallback_filenames ?? []).filter(
    (v) => typeof v === "string" && v !== "" && basename(v) === v && v !== "..",
  );
  const sections: string[] = [];
  let remaining = Math.min(
    1024 * 1024,
    settings.project_doc_max_bytes ?? 32768,
  );
  for (const dir of [settings.home, ...dirs]) {
    if (remaining <= 0) break;
    for (const name of dir === settings.home
      ? standard
      : [...standard, ...fallback]) {
      const body = await prefix(join(dir, name), remaining);
      if (!body) continue;
      remaining -= Buffer.byteLength(body);
      sections.push(
        "# AGENTS.md instructions for " +
          xml(dir) +
          "\n\n<INSTRUCTIONS>\n" +
          body +
          "\n</INSTRUCTIONS>",
      );
      break;
    }
  }
  return sections.join("\n\n");
}

export interface Skill {
  name: string;
  description: string;
  path: string;
}
export async function skills(
  settings: Settings,
  dirs: string[],
): Promise<Skill[]> {
  const entries = new Map<string, Skill>();
  const roots = [
    ...dirs.toReversed().map((d) => join(d, ".agents", "skills")),
    join(settings.home, "skills"),
  ];
  for (const root of roots) {
    if (!(await lstat(root).catch(() => null))?.isDirectory()) continue;
    const list = await readdir(root, { withFileTypes: true });
    for (const dir of list
      .sort((a, b) => a.name.localeCompare(b.name))
      .slice(0, 200)) {
      if (!dir.isDirectory()) continue;
      const path = join(root, dir.name, "SKILL.md");
      const header = (await prefix(path, 16_384)).match(
        /^---\r?\n([\s\S]*?)\r?\n---(?:\r?\n|$)/,
      )?.[1];
      if (!header) continue;
      try {
        const { name, description } = parse(header, { maxAliasCount: 0 });
        if (
          typeof name === "string" &&
          typeof description === "string" &&
          /^[\w.-]{1,100}$/.test(name) &&
          !entries.has(name)
        ) {
          entries.set(name, {
            name,
            description: description.trim().replace(/\s+/g, " ").slice(0, 512),
            path,
          });
        }
      } catch {
        /* A malformed skill is not an instruction. */
      }
    }
  }
  return [...entries.values()].slice(0, 100);
}

function catalog(entries: Skill[]): string {
  return [
    "<skills_instructions>",
    "## Skills",
    "A skill is a set of local instructions to follow that is stored in a `SKILL.md` file.",
    "### Available skills",
    ...entries.map(
      (s) =>
        "- " +
        s.name +
        ": " +
        xml(s.description) +
        " (file: " +
        xml(s.path) +
        ")",
    ),
    "### How to use skills",
    "When the user names a skill or the task clearly matches its description, announce it and read its SKILL.md. Resolve relative paths from that skill's directory. Load only relevant references. If it is missing, explain the problem and continue with the best available method.",
    "</skills_instructions>",
  ].join("\n");
}

export function permissionText(c: Settings, options: SessionOptions) {
  const full = c.sandbox === "danger-full-access";
  const mode = prompt(
    "permissions/sandbox_mode/" + c.sandbox.replaceAll("-", "_"),
  ).replaceAll(
    "{{ network_access }}",
    full || c.permissions?.network_access ? "enabled" : "restricted",
  );
  const policy =
    (!options.interactive && c.reviewer !== "auto_review") ||
    c.approval === "never"
      ? full
        ? "never_full_access"
        : "never"
      : c.approval === "untrusted"
        ? "unless_trusted"
        : "on_request";
  const guidance = prompt("permissions/approval_policy/" + policy);
  return [
    "<permissions instructions>",
    mode,
    guidance,
    ...(policy === "on_request" && c.features?.exec_permission_approvals
      ? [
          prompt(
            "permissions/approval_policy/on_request_rule_request_permission",
          ),
        ]
      : []),
    "</permissions instructions>",
  ].join("\n");
}

export function environment(c: Settings): string {
  const root = xml(c.root);
  const write = c.sandbox === "workspace-write";
  const full = c.sandbox === "danger-full-access";
  const entry = (access: string, path: string) =>
    `<entry access="${access}"><path>${path}</path></entry>`;
  const fs = full
    ? '<permission_profile type="disabled" />'
    : [
        '<permission_profile type="managed"><file_system type="restricted">',
        ...(c.permissions?.rules
          ? c.permissions.rules.map(({ access, target }) => {
              if (target.path) return entry(access, xml(target.path));
              if (target.glob)
                return `<entry access="${access}"><glob>${xml(target.glob)}</glob></entry>`;
              return `<entry access="${access}"><special>:${xml(target.special?.kind ?? "unknown")}</special></entry>`;
            })
          : [
              '<entry access="read"><special>:root</special></entry>',
              ...(write
                ? [
                    entry("write", root),
                    '<entry access="write"><special>:slash_tmp</special></entry><entry access="write"><special>:tmpdir</special></entry>',
                    ...[".git", ".agents", ".codex", ".aws"].map((name) =>
                      entry("read", join(root, name)),
                    ),
                  ]
                : []),
            ]),
        entry("deny", xml(c.home)),
        "</file_system></permission_profile>",
      ].join("");
  const date = new Date();
  const localDate = new Date(date.valueOf() - date.getTimezoneOffset() * 60000)
    .toISOString()
    .slice(0, 10);
  return `<environment_context>
  <cwd>${root}</cwd>
  <shell>${xml(basename(c.shell))}</shell>
  <current_date>${localDate}</current_date>
  <timezone>${Intl.DateTimeFormat().resolvedOptions().timeZone}</timezone>
  <filesystem><workspace_roots><root>${root}</root></workspace_roots>${fs}</filesystem>
</environment_context>`;
}

export async function initialContext(
  c: Settings,
  options: SessionOptions,
  model: Model,
): Promise<InputItem[]> {
  const dirs = c.trusted ? await projectPath(c.root) : [];
  const docs = await instructions(c, dirs);
  const list = await skills(c, dirs);
  let base =
    options.baseInstructions ||
    model.model_messages.instructions_template ||
    prompt("default");
  if (!options.interactive)
    base = base.replace(/^- If you create a checklist or task list,.*\n/m, "");
  const parts = [];
  if (list.length) parts.push(text(catalog(list)));
  parts.push(text(permissionText(c, options)));
  if (options.planMode)
    parts.push(
      text(
        "<collaboration_mode>\n" + prompt("plan") + "\n</collaboration_mode>",
      ),
    );
  if (c.instructions) parts.push(text(c.instructions));
  return [
    message("developer", text(base)),
    message("developer", ...parts),
    ...(docs ? [message("user", text(docs))] : []),
    message("user", text(environment(c))),
  ];
}
