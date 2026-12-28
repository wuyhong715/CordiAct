// Assemble the release catalog directly from the pinned source. No installed
// Codex binary, user configuration or local credentials enter the distribution.
import { build } from "esbuild";
import { mkdir, readFile, writeFile, readdir } from "node:fs/promises";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { fileURLToPath } from "node:url";
import { join } from "node:path";
const root = fileURLToPath(new URL("../", import.meta.url));
process.chdir(root);
execFileSync("python3", ["scripts/upstream.py", "--check"], {
  stdio: "inherit",
});
const read = (path) => readFile(path, "utf8");
const upstream = (path) => read(join(".upstream/codex-rs", path));
const lock = JSON.parse(await read("upstream/codex/release.json"));
const tools = JSON.parse(await read("upstream/codex/tools.json"));
const grammar = await upstream("core/assets/tools/apply_patch.lark");
if (
  tools.direct.find((t) => t.name === "apply_patch").format.definition !==
  grammar
)
  throw Error("apply_patch grammar differs from the pinned revision");
// Port the release feature *configuration catalog*, including historical
// and hosted entries. The Linux CLI's defaults are compared against the
// published binary in CI. This list is not the runtime capability list.
const features = [];
const featureAliases = {};
const identifiers = new Map();
const catalog = await upstream("features/src/lib.rs");
for (const block of catalog.split(/\n    FeatureSpec \{\n/).slice(1)) {
  const id = block.match(/id: Feature::(\w+)/)?.[1];
  const name = block.match(/key: "([\w.]+)"/)?.[1];
  const stage = block.match(/stage:[\s\S]*?Stage::(\w+)/)?.[1];
  const flag = block.match(/default_enabled: ([^,\n]+)/)?.[1];
  if (!id || !name || !stage || !flag)
    throw Error("unmatched Codex feature " + name);
  if (
    !["true", "false", "cfg!(windows)"].includes(flag) &&
    name !== "statsig_gates"
  )
    throw Error("unresolved Linux default for " + name);
  const param = (key) =>
    stage === "Experimental"
      ? block.match(new RegExp(key + ': "([^"]*)"'))[1]
      : null;
  identifiers.set(id, name);
  features.push({
    name,
    stage:
      stage === "Experimental"
        ? "beta"
        : stage[0].toLowerCase() + stage.slice(1),
    defaultEnabled: name === "statsig_gates" || flag === "true",
    displayName: param("name"),
    description: param("menu_description"),
    announcement: param("announcement"),
  });
}
const expectedFeatureCount = lock.version === "0.181.0-alpha.32" ? 266 : 255;
if (
  features.length !== expectedFeatureCount ||
  identifiers.size !== features.length
)
  throw Error("upstream feature catalog changed");
for (const [, key, id] of (await upstream("features/src/legacy.rs")).matchAll(
  /legacy_key: "(\w+)",\s+feature: Feature::(\w+)/g,
)) {
  if (!identifiers.has(id)) throw Error("unknown feature alias " + key);
  featureAliases[key] = identifiers.get(id);
}
const prompts = {};
for (const name of [
  "compact/prompt",
  "compact/summary_prefix",
  "review/rubric",
  "guardian/policy",
  "guardian/policy_template",
  ..."read_only workspace_write danger_full_access"
    .split(" ")
    .map((x) => "permissions/sandbox_mode/" + x),
  ..."never never_full_access on_request unless_trusted on_request_rule_request_permission"
    .split(" ")
    .map((x) => "permissions/approval_policy/" + x),
]) {
  prompts[name] = await upstream("prompts/templates/" + name + ".md");
}
// The fallback role bodies, shared guidance and modes are Rust string
// constants in this release. Preserve trailing newlines in raw literals.
prompts["agents/names"] = await upstream("core/assets/agent/agent_names.txt");
const roles = await upstream("prompts/src/model_messages/multi_agent.rs");
const hints = await upstream("prompts/src/multi_agent_instructions.rs");
for (const [key, source, name] of [
  ["root", roles, "DEFAULT_MULTI_AGENT_V2_ROOT_AGENT_USAGE_HINT_TEXT"],
  ["subagent", roles, "DEFAULT_MULTI_AGENT_V2_SUBAGENT_USAGE_HINT_TEXT"],
  ["explicit", roles, "EXPLICIT_REQUEST_ONLY_MULTI_AGENT_MODE_TEXT"],
  ["proactive", roles, "PROACTIVE_MULTI_AGENT_MODE_TEXT"],
  ["shared", hints, "DEFAULT_MULTI_AGENT_V2_SHARED_USAGE_HINT_TEXT"],
  ["wait", hints, "DEFAULT_MULTI_AGENT_V2_WAIT_AGENT_USAGE_HINT_TEXT"],
  ["overrides", hints, "DEFAULT_MULTI_AGENT_V2_MODEL_OVERRIDE_USAGE_HINT_TEXT"],
]) {
  prompts["agents/" + key] = stringConstant(source, name);
}
prompts["agents/direct_only"] = stringConstant(hints, "DIRECT_ONLY_USAGE_HINT");
function stringConstant(source, name) {
  const body = source.split("const " + name + ": &str =")[1]?.trimStart();
  if (!body?.startsWith('r#"') && !body?.startsWith('"'))
    throw Error("missing release text " + name);
  const value = body.startsWith('r#"')
    ? body.slice(3).split('"#;')[0]
    : JSON.parse(body.split("\n")[0].slice(0, -1));
  if (!value || value.length > 8192)
    throw Error("invalid release text " + name);
  return value;
}
for (const [file, constants] of [
  [
    "permissions_instructions",
    ["REQUEST_PERMISSIONS_TOOL", "AUTO_REVIEW_SUFFIX"],
  ],
  [
    "model_messages/permissions",
    [
      "WRITABLE_ROOT_TEMPLATE",
      "WRITABLE_ROOTS_TEMPLATE",
      "DENIED_READS_TEMPLATE",
    ],
  ],
  [
    "permissions_instructions/path_warnings",
    ["DENIED_READS_POLICY", "OMITTED_PERMISSION_PATHS"],
  ],
]) {
  const source = await upstream("prompts/src/" + file + ".rs");
  for (const name of constants)
    prompts["permissions/" + name] = stringConstant(source, name);
}
prompts["recap/prefix"] = stringConstant(
  await upstream("context-fragments/src/recap_prompt.rs"),
  "PROMPT_PREFIX",
);
prompts["collaboration/implement"] = stringConstant(
  await upstream("tui/src/chatwidget/plan_implementation.rs"),
  "PLAN_IMPLEMENTATION_CODING_MESSAGE",
);
const side = await upstream("context-fragments/src/side_conversation.rs");
const temporary = side.match(/instructions\.push_str\(("[^\n]+")\);/)?.[1];
if (!temporary) throw Error("missing temporary side policy");
prompts["side/boundary"] =
  stringConstant(side, "SIDE_BOUNDARY_TITLE") +
  "\n\n" +
  stringConstant(side, "SIDE_BOUNDARY_PROMPT");
prompts["side/policy"] =
  stringConstant(side, "SIDE_DEVELOPER_INSTRUCTIONS") + JSON.parse(temporary);
const review = await upstream("prompts/src/review_request.rs");
for (const name of [
  "UNCOMMITTED_PROMPT",
  "BASE_BRANCH_PROMPT",
  "BASE_BRANCH_PROMPT_BACKUP",
  "COMMIT_PROMPT",
  "COMMIT_PROMPT_WITH_TITLE",
]) {
  const start = "const " + name + ": &str = ";
  const source = review.split("\n").find((line) => line.startsWith(start));
  if (!source?.endsWith(";")) throw Error("missing review template " + name);
  prompts["review/" + name] = JSON.parse(source.slice(start.length, -1));
}
for (const name of ["exit_success", "exit_interrupted"]) {
  prompts["review/" + name] = await upstream(
    "prompts/templates/review/" + name + ".xml",
  );
}
for (const suffix of ["", "_v2"]) {
  for (const name of [
    "stage_one_system",
    "stage_one_input",
    "consolidation",
    "read_path",
  ]) {
    const path = name === "read_path" ? "ext/memories" : "memories/write";
    prompts["memories/" + name + suffix] = await upstream(
      path + "/templates/memories/" + name + suffix + ".md",
    );
  }
}
const memorySource = await upstream("memories/write/src/lib.rs");
for (const name of [
  "EXTENSIONS_FOLDER_STRUCTURE",
  "EXTENSIONS_PRIMARY_INPUTS",
]) {
  const block = memorySource
    .split("const " + name + ': &str = r#"')[1]
    ?.split('"#;')[0];
  if (!block) throw Error("missing memory template " + name);
  prompts["memories/" + name.toLowerCase()] = block.trim();
}
prompts["memories/ad_hoc"] = await upstream(
  "memories/write/templates/extensions/ad_hoc/instructions.md",
);
for (const mode of ["plan", "default"])
  prompts["collaboration/" + mode] = await upstream(
    "collaboration-mode-templates/templates/" + mode + ".md",
  );
for (const name of ["continuation", "budget_limit", "objective_updated"])
  prompts["goals/" + name] = await upstream(
    "ext/goal/templates/goals/" + name + ".md",
  );
prompts.init = await upstream("tui/assets/prompt_for_init_command.md");
prompts.default = await upstream("models-manager/prompt.md");
const { models } = JSON.parse(await upstream("models-manager/models.json"));
// Include the actual release sample tree, including references, icons and
// licenses. These files are installed as data, never executed at discovery.
const samples = ".upstream/codex-rs/skills/src/assets/samples";
const skillFiles = {};
for (const entry of (
  await readdir(samples, { recursive: true, withFileTypes: true })
).sort((a, b) => a.name.localeCompare(b.name))) {
  if (entry.isDirectory()) continue;
  if (!entry.isFile()) throw Error("invalid bundled skill file");
  const path = join(entry.parentPath, entry.name);
  skillFiles[path.slice(samples.length + 1)] = (await readFile(path)).toString(
    "base64",
  );
}
if (!skillFiles["skill-creator/SKILL.md"])
  throw Error("missing bundled skills");
const catalogPrompt = await upstream("ext/skills/src/catalog_prompt.rs");
const usage = catalogPrompt
  .split(
    'r###"- Discovery: The list above is the skills available in this session ({fields}{path}).',
  )[1]
  ?.split('"###')[0];
if (!usage?.includes("- Safety and fallback:"))
  throw Error("missing skill usage instructions");
prompts["skills/usage"] =
  "- Discovery: The list above is the skills available in this session ({fields}{path})." +
  usage;
const client = JSON.parse(await read("package.json"));
const data = {
  memories: JSON.parse(await read("upstream/codex/memories.json")),
  guardian: JSON.parse(await read("upstream/codex/guardian.json")),
  permissions: JSON.parse(await read("upstream/codex/permissions.json")),
  resources: JSON.parse(await read("upstream/codex/resources.json")),
  auxiliary: JSON.parse(await read("upstream/codex/deferred.json")),
  version: client.version,
  codex: lock.version,
  commit: lock.commit,
  tools,
  skillFiles,
  features,
  featureAliases,
  prompts,
  models,
};
await mkdir("dist", { recursive: true });
const assets = JSON.stringify(data);
await writeFile("dist/codex.json", assets);
const helpers = await Promise.all(
  ["settled", "content"].map((name) =>
    upstream("code-mode-runtime/src/runtime/" + name + ".js"),
  ),
);
// Stable and experimental protocol exports are published with the source
// release. Keep them compressed until an explicit export request.
const exportsByChannel = {};
for (const channel of ["stable", "experimental"]) {
  const path =
    ".upstream/codex-rs/app-server-protocol/schema/precomputed/app-server-exports-" +
    channel +
    ".json.zst";
  exportsByChannel[channel] = (await readFile(path)).toString("base64");
}
const result = await build({
  define: {
    "process.env.WS_NO_BUFFER_UTIL": "true",
    "process.env.WS_NO_UTF_8_VALIDATE": "true",
    CODEX_PROTOCOL_EXPORTS: JSON.stringify(exportsByChannel),
    CODEX_CELL_HELPERS: JSON.stringify(helpers.join("\n")),
  },
  entryPoints: {
    cli: "packages/cli/src/main.ts",
    cell: "packages/agent/src/tools/worker.ts",
  },
  outdir: "dist",
  outExtension: { ".js": ".mjs" },
  bundle: true,
  platform: "node",
  target: "node26",
  format: "esm",
  metafile: true,
  legalComments: "linked",
  charset: "utf8",
  banner: {
    js: "import {createRequire} from 'node:module'; const require=createRequire(import.meta.url);",
  },
});
await writeFile("dist/bundle.meta.json", JSON.stringify(result.metafile));
const external = Object.values(result.metafile.outputs).flatMap((o) =>
  o.imports.filter((i) => i.external && !i.path.startsWith("node:")),
);
if (external.some((i) => !createBuiltinSet().has(i.path)))
  throw Error("runtime npm dependency: " + JSON.stringify(external));
function createBuiltinSet() {
  return new Set(process.getBuiltinModule("module").builtinModules);
}
console.log("Codex catalog", createHash("sha256").update(assets).digest("hex"));
