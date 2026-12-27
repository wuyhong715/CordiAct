// Terminal counterpart of the standard MCP form and URL modes in the
// OpenAI Codex rust-v0.180.0 approval UI (Apache-2.0).
import {
  mcpChoices,
  validMcpField,
  type McpField,
  type McpInput,
  type Interaction,
  type Dict,
} from "@cordiact/agent";

function parse(field: McpField, reply: string) {
  if (field.type === "string") return reply;
  if (field.type === "array")
    return reply.split(",").map((entry) => entry.trim());
  if (field.type === "boolean")
    return reply === "true" ? true : reply === "false" ? false : undefined;
  if (/^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[Ee][+-]?\d+)?$/.test(reply))
    return Number(reply);
}

function hint(field: McpField) {
  const choices = mcpChoices(field);
  if (choices)
    return (
      choices.join(" / ") +
      (field.type === "array" ? "  ·  多项用逗号分隔" : "")
    );
  if (field.type === "boolean") return "true / false";
  if (field.type === "string")
    return ("format" in field && field.format) || "文本";
  return field.type === "integer" ? "整数" : "数字";
}

export async function terminalInput(
  request: McpInput,
  signal: AbortSignal,
  ask: Interaction["ask"],
  line: (value: unknown) => string,
) {
  const title = "MCP · " + request.serverName + "\n" + line(request.message);
  const data: Dict = Object.create(null);
  let details: string;
  if (request.mode === "url") {
    details = "请自行核实网址，确认已完成操作后再答复\n" + request.url;
  } else {
    const { properties, required = [] } = request.requestedSchema;
    for (const [key, field] of Object.entries(properties)) {
      if (!field) return;
      const optional = !required.includes(key);
      const label = [key, field.title, field.description]
        .filter(Boolean)
        .map(line)
        .join(" · ");
      const prompt =
        title +
        "\n" +
        label +
        "  ·  " +
        line(hint(field)) +
        (optional ? "  ·  输入 /skip 跳过" : "  ·  必填") +
        "\n请勿输入密码或密钥，按 Esc 取消";
      let invalid = false;
      while (true) {
        const reply = await ask(
          prompt + (invalid ? "\n格式或取值不符合要求，请重试" : ""),
          [],
          signal,
        );
        if (!reply) return { action: "cancel" };
        if (optional && reply === "/skip") break;
        const value = parse(field, reply);
        if (validMcpField(field, value)) {
          data[key] = value;
          break;
        }
        invalid = true;
      }
    }
    details =
      "以下内容将发送给 " +
      request.serverName +
      "\n" +
      JSON.stringify(data, null, 2);
  }
  const confirmed = await ask(
    title + "\n" + details + "\n输入 yes 发送确认，直接回车拒绝",
    [],
    signal,
  );
  return confirmed?.trim() === "yes"
    ? { action: "accept", content: data }
    : { action: "decline" };
}
