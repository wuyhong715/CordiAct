// Port of Codex rust-v0.180.0 prompts/src/permissions_instructions.rs,
// permissions_instructions/{approval_instructions,path_warnings,writable_roots}.rs.
// The Rust sandbox resolves access. These descriptions never grant permissions.
import { assets, prompt, type Model } from "../assets.ts";
import type { SessionOptions, Settings } from "../types.ts";

function sections(c: Settings): string[] {
  const paths = c.permissions;
  if (!paths) return [];
  const omitted = prompt("permissions/OMITTED_PERMISSION_PATHS");
  let budget = 32 * 1024 - Buffer.byteLength(omitted) - 1;
  let truncated = false;
  function bounded(values: string[], sort = false): string[] {
    const unique = [...new Set(values)];
    if (sort)
      unique.sort((a, b) => Buffer.compare(Buffer.from(a), Buffer.from(b)));
    return unique.filter((value) => {
      const cost = Buffer.byteLength(value) + 10;
      if (cost > budget || /[\x00-\x1f\x7f\u2028\u2029]/u.test(value)) {
        truncated = true;
        return false;
      }
      budget -= cost;
      return true;
    });
  }

  const result: string[] = [];
  const writable = bounded(paths.writable_roots, true);
  const deny = (paths.rules ?? []).filter((r) => r.access === "deny");
  const denied = bounded(deny.flatMap((r) => r.target.path ?? []));
  const globs = bounded(
    deny.flatMap((r) => r.target.glob ?? []),
    true,
  );
  const quote = (v: string) => "`" + v.replaceAll("`", "\\`") + "`";
  if (writable.length)
    result.push(
      prompt(
        writable.length === 1
          ? "permissions/WRITABLE_ROOT_TEMPLATE"
          : "permissions/WRITABLE_ROOTS_TEMPLATE",
      ).replace("{{ roots }}", () => writable.map(quote).join(", ")),
    );
  if (denied.length || globs.length) {
    const facts = [
      prompt("permissions/DENIED_READS_POLICY"),
      ...denied.map((path) => "- path " + quote(path)),
      ...globs.map((glob) => "- glob " + quote(glob)),
    ];
    result.push(
      prompt("permissions/DENIED_READS_TEMPLATE").replace(
        "{{ denied_reads }}",
        () => facts.join("\n"),
      ),
    );
  }
  if (truncated) result.push(omitted);
  return result;
}

function approval(c: Settings, options: SessionOptions, model: Model) {
  const auto = c.reviewer === "auto_review";
  const never = c.approval === "never" || (!options.interactive && !auto);
  const policy = never
    ? "never"
    : c.approval === "untrusted"
      ? "unless_trusted"
      : "on_request";
  const override =
    model.model_messages?.approvals?.[
      policy === "on_request" && auto ? "on_request_auto_review" : policy
    ];
  if (override != null) return override;
  if (never)
    return prompt(
      "permissions/approval_policy/" +
        (c.sandbox === "danger-full-access" ? "never_full_access" : "never"),
    );

  // The request-permission variant replaces the escalation section. Preserve
  // the release's final newline between separately joined instructions.
  const variant =
    policy === "on_request" && c.features?.exec_permission_approvals
      ? "on_request_rule_request_permission"
      : policy;
  const parts = [assets.prompts["permissions/approval_policy/" + variant]!];
  if (c.features?.request_permissions_tool)
    parts.push(prompt("permissions/REQUEST_PERMISSIONS_TOOL"));
  if (auto) parts.push(prompt("permissions/AUTO_REVIEW_SUFFIX"));
  return parts.join("\n\n").trimEnd();
}

export function permissionText(
  c: Settings,
  options: SessionOptions,
  model: Model,
) {
  const name = c.sandbox.replaceAll("-", "_");
  const mode = (
    model.model_messages?.permissions?.[name] ??
    prompt("permissions/sandbox_mode/" + name)
  ).replaceAll(
    "{{ network_access }}",
    c.sandbox === "danger-full-access" || c.permissions?.network_access
      ? "enabled"
      : "restricted",
  );
  const body = [
    mode,
    approval(c, options, model),
    ...(options.noEnvironment ? [] : sections(c)),
  ].filter(Boolean);
  return body.length
    ? [
        "<permissions instructions>",
        ...body,
        "</permissions instructions>",
      ].join("\n")
    : "";
}
