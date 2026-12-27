// Assemble the release catalog directly from the pinned source. No installed
// Codex binary, user configuration or local credentials enter the distribution.
import { build } from "esbuild";
import { mkdir, readFile, writeFile } from "node:fs/promises";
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
// Keep the release order and lifecycle stages, but only advertise switches
// backed by this port. In particular no cloud-only or removed toggles.
const supported = new Set([
  "memories",
  "exec_permission_approvals",
  "request_permissions_tool",
  "multi_agent",
  "multi_agent_v2",
  "default_mode_request_user_input",
  "goals",
]);
const features = [];
const catalog = await upstream("features/src/lib.rs");
for (const [, name, stage, value] of catalog.matchAll(
  /audience: Audience::General,\s+key: "([a-z0-9_]+)",\s+stage: Stage::(Stable|UnderDevelopment|Deprecated),\s+default_enabled: (true|false),/g,
)) {
  if (!supported.delete(name)) continue;
  features.push({
    name,
    stage: stage[0].toLowerCase() + stage.slice(1),
    defaultEnabled: value === "true",
  });
}
if (supported.size) throw Error("unmatched Codex feature: " + [...supported]);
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
  features,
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
const result = await build({
  define: { CODEX_CELL_HELPERS: JSON.stringify(helpers.join("\n")) },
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
