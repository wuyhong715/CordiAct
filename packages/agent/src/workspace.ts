import type { Parameters, Plugin, Receipt, Turn } from "@cordiact/sdk";

export function contents(r: Receipt) {
  if (r.status !== "ok") return r.error ?? r.status;
  return String(
    r.value.text ?? r.value.stdout ?? JSON.stringify(r.value, null, 2),
  );
}

export async function rootRules(t: Turn, list: Receipt) {
  const { entries, next_offset, truncated } = list.value;
  if (!Array.isArray(entries)) return;
  // Absence on a partial directory page says nothing about AGENTS.md.
  if (!entries.includes("AGENTS.md") && !next_offset && !truncated) return;
  const r = await t.perform("context.rules", {
    kind: "read",
    path: "AGENTS.md",
    optional: true,
  });
  return r.value.missing ? undefined : r;
}

function readPage(r: Receipt, path: string, line: number) {
  if (r.status !== "ok") return contents(r);
  const { text, next_line, clipped_line } = r.value;
  const result =
    typeof text === "string" && text.trim()
      ? text
      : line === 1
        ? "文件为空或只有空白字符。"
        : "此页没有可显示的内容。";
  return [
    result,
    clipped_line && "此行超过单页上限，已省略行尾。",
    next_line && `继续阅读  /read --line=${next_line} ${path}`,
  ]
    .filter(Boolean)
    .join("\n\n");
}

export function listingText(r: Receipt, offset = 0) {
  const { entries, next_offset, truncated } = r.value;
  if (r.status !== "ok" || !Array.isArray(entries)) return contents(r);
  return [
    entries.length ? entries.join("   ") : offset ? "没有更多项目。" : "空目录",
    next_offset && `下一页  /inspect --offset=${next_offset}`,
    truncated && "目录超过扫描上限，部分项目未列出。",
  ]
    .filter(Boolean)
    .join("\n\n");
}

export const workspace: Plugin = {
  id: "workspace",
  activate(ctx) {
    ctx.action({
      id: "inspect",
      title: "项目概览",
      description: "列出根目录，阅读项目约定。可用 /inspect --offset=200 翻页",
      async run(t) {
        const args = t.prompt.trim();
        if (args && !/^--offset=\d{1,4}$/.test(args))
          return "用法 /inspect 或 /inspect --offset=200";
        const offset = args ? Number(args.slice(9)) : 0;
        const r = await t.perform("root", { kind: "list", path: ".", offset });
        const rules = !offset && (await rootRules(t, r));
        return [
          listingText(r, offset),
          rules && `AGENTS.md\n${readPage(rules, "AGENTS.md", 1)}`,
        ]
          .filter(Boolean)
          .join("\n\n");
      },
    });
    ctx.action({
      id: "read",
      title: "读取文件",
      description: "/read 文件路径，或 /read --line=起始行 文件路径",
      async run(t) {
        const args = t.prompt.trim();
        const page = /^--line=(\d+)\s+(.+)$/u.exec(args);
        const path = page?.[2] ?? args;
        const line = page ? Number(page[1]) : 1;
        if (
          !path ||
          (!page && args.startsWith("--line=")) ||
          !Number.isSafeInteger(line) ||
          line < 1
        )
          return "用法 /read 文件路径 或 /read --line=起始行 文件路径";
        const r = await t.perform("read", {
          kind: "read",
          path,
          start_line: line,
        });
        return readPage(r, path, line);
      },
    });
    ctx.action({
      id: "search",
      title: "搜索项目",
      description: "/search 关键词",
      async run(t) {
        const r = await t.perform("search", {
          kind: "search",
          path: ".",
          query: t.prompt,
        });
        const { matches, skipped, truncated } = r.value;
        if (r.status !== "ok" || !Array.isArray(matches)) return contents(r);
        const rows = matches.map((item) => {
          const row = item as Parameters;
          return `${row.path}:${row.line}  ${row.text}`;
        });
        if (!rows.length) rows.push("已检索的文件中未找到匹配项。");
        if (skipped) rows.push(`已跳过 ${skipped} 个文件或目录。`);
        if (truncated) rows.push("已达检索上限，结果不完整。");
        return rows.join("\n");
      },
    });
    ctx.action({
      id: "run",
      title: "运行命令",
      description:
        "/run [--read-only|--workspace|--host] 命令，默认遵守当前权限",
      async run(t) {
        const line = t.prompt.trim();
        const match = /^--(read-only|workspace|host)(?:\s+|$)/u.exec(line);
        const script = line.slice(match?.[0].length ?? 0);
        if (!script || (line.startsWith("--") && !match))
          return "用法 /run [--read-only|--workspace|--host] 命令";
        const command = {
          kind: "command" as const,
          program: "/bin/sh",
          args: ["-c", script],
        };
        const scope = match?.[1];
        const r = await t.perform(
          "command",
          scope === "host"
            ? {
                ...command,
                scope,
                justification:
                  "本次 /run 明确申请在本机执行，可访问项目外文件和网络",
              }
            : scope === "workspace" || scope === "read-only"
              ? { ...command, scope }
              : command,
        );
        if (r.error) return r.error;
        const v = r.value;
        return [
          `退出码 ${v.exit_code ?? "未知"}` +
            (v.sandbox ? `  ·  ${v.sandbox}` : ""),
          v.reason,
          v.omitted_inputs ? `副本已跳过 ${v.omitted_inputs} 项` : "",
          v.omitted_outputs ? `已忽略 ${v.omitted_outputs} 项临时输出` : "",
          Array.isArray(v.written) && v.written.length
            ? `已回写  ${v.written.join("、")}`
            : "",
          `${v.stdout ?? ""}${v.stderr ?? ""}`,
        ]
          .filter(Boolean)
          .join("\n");
      },
    });
  },
};
