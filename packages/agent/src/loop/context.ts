// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/agents_md.rs
// and codex-rs/ext/skills/src/catalog_prompt.rs (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import { constants } from "node:fs";
import { lstat, open } from "node:fs/promises";
import { basename, dirname, join } from "node:path";
import { skills, skillLines } from "./skills.ts";
export { skills } from "./skills.ts";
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

function catalog(lines: string[]): string {
  return [
    "<skills_instructions>",
    "## Skills",
    "A skill is a set of local instructions to follow that is stored in a `SKILL.md` file.",
    "### Available skills",
    ...lines,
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
  const date = new Date();
  const localDate = new Date(date.valueOf() - date.getTimezoneOffset() * 60000)
    .toISOString()
    .slice(0, 10);
  if (disabled)
    return `<environment_context>
  <current_date>${localDate}</current_date>
  <timezone>${Intl.DateTimeFormat().resolvedOptions().timeZone}</timezone>
</environment_context>`;
  return `<environment_context>
  <cwd>${root}</cwd>
  <shell>${xml(basename(c.shell))}</shell>
  <current_date>${localDate}</current_date>
  <timezone>${Intl.DateTimeFormat().resolvedOptions().timeZone}</timezone>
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
  let base =
    options.baseInstructions ||
    model.model_messages.instructions_template ||
    prompt("default");
  if (!options.interactive)
    base = base.replace(/^- If you create a checklist or task list,.*\n/m, "");
  const parts = [];
  const rows = skillLines(
    list,
    c.model_context_window ?? model.context_window,
    c.skills?.max_context_tokens,
  );
  if (rows.length) parts.push(text(catalog(rows)));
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
    message(
      "user",
      ...(docs ? [text(docs)] : []),
      text(environment(c, options.noEnvironment)),
    ),
  ];
}
