import type { Call, Parameters, Receipt, ToolSpec, Turn } from "@cordiact/sdk";

interface LocalTool extends ToolSpec {
  invoke(input: Parameters): Promise<Parameters>;
}

/** Add tools to this turn only. The regular catalog and ordinary agent
 * permissions never change when a teammate or a learning turn ends. */
export function withTools(turn: Turn, tools: LocalTool[]): Turn {
  const names = new Set(turn.tools().map((t) => t.name));
  for (const t of tools) {
    if (names.has(t.name)) throw Error("工具重名 " + t.name);
    names.add(t.name);
  }
  return {
    ...turn,
    tools: () => [
      ...turn.tools(),
      ...tools.map(({ name, description, parameters }) => ({
        name,
        description,
        parameters,
      })),
    ],
    async dispatch(call: Call) {
      const local = tools.find((t) => t.name === call.name);
      if (!local) return turn.dispatch(call);
      const args = JSON.parse(call.arguments);
      if (!args || typeof args !== "object" || Array.isArray(args))
        throw Error("无效的工具参数");
      const receipt: Receipt = {
        id: call.id,
        status: "ok",
        value: await local.invoke(args),
      };
      return JSON.stringify(receipt);
    },
  };
}
export function strings(...keys: string[]): Parameters {
  return {
    type: "object",
    properties: Object.fromEntries(keys.map((k) => [k, { type: "string" }])),
    required: keys,
    additionalProperties: false,
  };
}
