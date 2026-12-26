import type { Plugin } from "@cordiact/sdk";

const markers: Plugin = {
  id: "project-markers",
  activate(ctx) {
    ctx.action({
      id: "markers",
      title: "查找待办",
      description: "/markers 默认查找 TODO，也可指定其他单行标记",
      async run(turn) {
        const query = turn.prompt.trim() || "TODO";
        const receipt = await turn.perform("markers", {
          kind: "search",
          path: ".",
          query,
        });
        if (receipt.status !== "ok") return receipt.error ?? receipt.status;
        const { matches, truncated, skipped } = receipt.value;
        if (!Array.isArray(matches)) throw Error("搜索结果格式无效");
        const rows = [`找到 ${matches.length} 处 ${query}`];
        for (const match of matches) {
          if (!match || typeof match !== "object" || Array.isArray(match))
            throw Error("匹配项格式无效");
          rows.push(`${match.path}:${match.line}  ${match.text}`);
        }
        if (truncated || skipped) rows.push("部分内容未检索。");
        return rows.join("\n");
      },
    });
  },
};
export default markers;
