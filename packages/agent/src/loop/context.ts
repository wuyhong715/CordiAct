// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/agents_md.rs
// and codex-rs/ext/skills/src/catalog_prompt.rs (Apache-2.0).
import { baseInstructions, collaboration } from "./collaboration.ts";
import { randomUUIDv7 } from "node:crypto";
import { constants } from "node:fs";
import { lstat, open } from "node:fs/promises";
import { basename, dirname, join, relative } from "node:path";
import { skills, skillLines, type Skill } from "./skills.ts";
export { skills } from "./skills.ts";
import { assets, type Model } from "../assets.ts";
import { permissionText } from "./permission-prompt.ts";
import type { Content, InputItem, SessionOptions, Settings } from "../types.ts";
import { PromptSectionAssembler } from "./prompt-sections.ts";
export { PromptSectionAssembler } from "./prompt-sections.ts";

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
  disabled = false,
  sources?: string[],
): Promise<string> {
  const standard = ["AGENTS.override.md", "AGENTS.md"];
  const fallback = (settings.project_doc_fallback_filenames ?? []).filter(
    (v) => typeof v === "string" && v !== "" && basename(v) === v && v !== "..",
  );
  let user = "";
  const project: string[] = [];
  let remaining = Math.min(
    1024 * 1024,
    settings.project_doc_max_bytes ?? 32768,
  );
  for (const dir of new Set([settings.home, ...dirs])) {
    const home = dir === settings.home;
    if (!home && remaining <= 0) break;
    for (const name of home ? standard : [...standard, ...fallback]) {
      const path = join(dir, name);
      const body = await prefix(path, home ? 1024 * 1024 : remaining);
      if (!body) continue;
      sources?.push(path);
      if (home) user = body;
      else {
        remaining -= Buffer.byteLength(body);
        project.push(body);
      }
      break;
    }
  }
  const body = [user, project.join("\n\n")]
    .filter(Boolean)
    .join("\n\n--- project-doc ---\n\n");
  if (!body) return "";
  const suffix = disabled ? "" : " for " + xml(settings.root);
  return (
    "# AGENTS.md instructions" +
    suffix +
    "\n\n<INSTRUCTIONS>\n" +
    body +
    "\n</INSTRUCTIONS>"
  );
}

function catalog(list: Skill[], c: Settings, model: Model): string {
  const omit = c.features?.omit_skill_descriptions !== false;
  const visible = list
    .filter((s) => !s.explicitOnly)
    .sort(
      (a, b) => Number(b.scope === "system") - Number(a.scope === "system"),
    );
  const root = (s: Skill) =>
    s.pluginId
      ? join(c.home, "plugins", "cache", s.pluginId.split("@")[1]!)
      : dirname(dirname(s.path));
  const roots = [...new Set(visible.map(root))].sort();
  const compact = visible.map((s) => ({
    ...s,
    description: omit ? "" : s.description,
    path: "r" + roots.indexOf(root(s)) + "/" + relative(root(s), s.path),
  }));
  const lines = skillLines(
    compact,
    c.model_context_window ?? model.context_window,
    c.skills?.max_context_tokens,
  );
  if (!lines.length) return "";
  const usage = assets.prompts["skills/usage"]!.replace(
    "{fields}",
    omit ? "name" : "name + description",
  )
    .replace("{path}", " + short path")
    .replace(
      "{location}",
      " at the listed paths after expanding the matching alias from `### Skill roots`",
    )
    .replace("{trigger}", omit ? "name" : "description")
    .replace("{target}", "the path")
    .replace(
      "{open}",
      "expand the listed short `path` with the matching alias from `### Skill roots`, then open",
    )
    .replace("{expanded}", "expanded ");
  return [
    "<skills_instructions>",
    "## Skills",
    "A skill is a set of local instructions to follow that is stored in a `SKILL.md` file. Below is the list of skills that can be used. Each entry includes a " +
      (omit ? "name and" : "name, description, and") +
      " a short path that can be expanded into an absolute path using the skill roots table.",
    "### Skill roots",
    ...roots.map((path, i) => "- `r" + i + "` = `" + xml(path) + "`"),
    "### Available skills",
    ...lines,
    ...(model.include_skills_usage_instructions === false
      ? []
      : ["### How to use skills", usage]),
    "</skills_instructions>",
  ].join("\n");
}

export function environment(c: Settings, disabled = false): string {
  const root = xml(c.root);
  const paths = c.permissions?.workspace_roots ?? [c.root];
  const roots = paths.length
    ? "<workspace_roots>" +
      paths.map((path) => "<root>" + xml(path) + "</root>").join("") +
      "</workspace_roots>"
    : "";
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
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  const timezone = zone === "UTC" ? "Etc/UTC" : zone;
  const date = new Date();
  const localDate = new Date(date.valueOf() - date.getTimezoneOffset() * 60000)
    .toISOString()
    .slice(0, 10);
  if (disabled)
    return `<environment_context>
  <current_date>${localDate}</current_date>
  <timezone>${timezone}</timezone>
</environment_context>`;
  return `<environment_context>
  <cwd>${root}</cwd>
  <shell>${xml(basename(c.shell))}</shell>
  <current_date>${localDate}</current_date>
  <timezone>${timezone}</timezone>
  <filesystem>${roots}${fs}</filesystem>
</environment_context>`;
}

export async function initialContext(
  c: Settings,
  options: SessionOptions,
  model: Model,
): Promise<InputItem[]> {
  if (options.isolated) {
    if (!options.baseInstructions || !c.instructions)
      throw Error("missing isolated thread instructions");
    return [
      message("developer", text(options.baseInstructions)),
      message("developer", text(c.instructions)),
    ];
  }
  const dirs =
    c.trusted && !options.noEnvironment ? await projectPath(c.root) : [];
  const docs = await instructions(c, dirs, options.noEnvironment);
  const list =
    c.skills?.include_instructions === false ? [] : await skills(c, dirs);
  const base = baseInstructions(c, options, model);
  const rows = catalog(list, c, model);
  const permissions = permissionText(c, options, model);
  const mode = collaboration(c, options, model);
  const assembler = new PromptSectionAssembler(message);
  assembler.add({
    id: "base",
    role: "developer",
    mergeKey: "base",
    order: 10,
    content: [text(base)],
  });
  for (const [id, body] of [
    ["instructions", c.instructions],
    ["skills", rows],
    ["permissions", permissions],
    ["collaboration", mode],
  ] as const) {
    if (body)
      assembler.add({
        id,
        role: "developer",
        mergeKey: "developer",
        order: 20,
        content: [text(body)],
      });
  }
  assembler.add({
    id: "environment",
    role: "user",
    mergeKey: "environment",
    order: 30,
    content: [
      ...(docs ? [text(docs)] : []),
      text(environment(c, options.noEnvironment)),
    ],
  });
  return assembler.assemble();
}
