import type { Parameters, Plugin } from "@cordiact/sdk";

// Stable android_* aliases are assigned only to the CordiHost stdio adapter.
// A direct action works offline, without sending a prompt to a model.
export const phone: Plugin = {
  id: "cordihost",
  activate(ctx) {
    ctx.action({
      id: "phone",
      title: "CordiHost 手机工具",
      description: "列出已连接的工具，或用 /phone status 查看宿主状态",
      async run(t) {
        const tools = t.mcp.filter((item) => item.name.startsWith("android_"));
        if (t.mode !== "code" || tools.length === 0)
          return "请在 CordiHost 的 Debian 来宾中输入 /code，再核对并提交 /cordihost --trust。手机目录和应用访问需在宿主「Agent 与目录」中授权。";
        const line = t.prompt.trim();
        if (!line) {
          return [
            "手机目录使用用户授权的别名，本地路径相对于 ~/Share。所有调用单独审批。",
            '示例  /phone status   /phone dirs   /phone ls {"remote":"d1"}',
            ...tools.map((item) => {
              const properties = item.parameters.properties;
              const keys =
                properties && typeof properties === "object"
                  ? Object.keys(properties).join(", ")
                  : "";
              const help = item.description.split(item.name + ". ").at(-1);
              return `/phone ${item.name.slice(8)} ${keys && "{" + keys + "}"}   ${help}`;
            }),
          ].join("\n");
        }
        const command = line.split(/\s/, 1)[0]!;
        const tool = tools.find((item) => item.name === "android_" + command);
        if (!tool) return "未知手机工具。输入 /phone 查看已连接的工具。";
        let args: Parameters;
        try {
          const data: unknown = JSON.parse(
            line.slice(command.length).trim() || "{}",
          );
          if (!data || typeof data !== "object" || Array.isArray(data))
            throw Error();
          args = data as Parameters;
        } catch {
          return '手机工具参数应为 JSON 对象，例如 /phone ls {"remote":"d1"}。';
        }
        const receipt = await t.perform("phone", {
          kind: "mcp",
          server: "local",
          tool: tool.name,
          arguments: args,
        });
        if (receipt.error) return receipt.error;
        const content = receipt.value.content;
        const text = Array.isArray(content)
          ? content
              .map((item) =>
                item &&
                typeof item === "object" &&
                !Array.isArray(item) &&
                typeof item.text === "string"
                  ? item.text
                  : JSON.stringify(item),
              )
              .join("\n")
          : "";
        const title =
          receipt.status === "ok" ? "CordiHost" : "CordiHost 未完成操作";
        return `${title} · ${command}\n${text}`;
      },
    });
  },
};
