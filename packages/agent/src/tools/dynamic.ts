// Port of OpenAI Codex rust-v0.180.0 protocol/src/dynamic_tools.rs,
// app-server/src/{dynamic_tools,request_processors/thread_processor}.rs
// and tools/src/dynamic_tool.rs (Apache-2.0).
import type { DynamicToolSpec } from "@codex-v2/DynamicToolSpec";
import type { DynamicToolCallOutputContentItem as OutputItem } from "@codex-v2/DynamicToolCallOutputContentItem";
import type { DynamicToolNamespaceTool as FunctionTool } from "@codex-v2/DynamicToolNamespaceTool";
import type { JsonValue } from "@codex-protocol/serde_json/JsonValue";
import { record, object, string, type Content, type Dict } from "../types.ts";
import type { Turn } from "../turn.ts";
import type { Definition } from "./router.ts";

const reserved = new Set(
  "api_tool browser computer container file_search functions image_gen multi_tool_use python python_user_visible submodel_delegator terminal tool_search web".split(
    " ",
  ),
);

function identifier(raw: unknown, namespace = false) {
  const name = string(raw);
  if (!/^[a-zA-Z0-9_-]+$/.test(name) || name.length > (namespace ? 64 : 128))
    throw Error("invalid dynamic tool identifier");
  if (
    name === "mcp" ||
    name.startsWith("mcp__") ||
    (namespace && reserved.has(name))
  )
    throw Error("reserved dynamic tool identifier " + name);
  return name;
}

function collect<T>(seen: Set<string>, name: string, value: T): T {
  if (seen.has(name))
    throw Error("duplicate dynamic tool or namespace " + name);
  seen.add(name);
  return value;
}

function schema(input: unknown) {
  if (
    !record(input) ||
    (input.type != null && input.type !== "object") ||
    (input.properties != null && !record(input.properties)) ||
    (input.required != null &&
      (!Array.isArray(input.required) ||
        input.required.some((x) => typeof x !== "string")))
  )
    throw Error("expected a dynamic tool input object schema");
  return input as JsonValue;
}

function fn(data: Dict, namespace: boolean, legacy: boolean): FunctionTool {
  if (
    !legacy &&
    (data.type !== "function" ||
      "namespace" in data ||
      "exposeToContext" in data)
  )
    throw Error(
      "dynamic tools must use either canonical or legacy format consistently",
    );
  const name = identifier(data.name);
  if (
    (data.deferLoading != null && typeof data.deferLoading !== "boolean") ||
    (data.exposeToContext != null && typeof data.exposeToContext !== "boolean")
  )
    throw Error("invalid dynamic tool visibility");
  const deferred = data.deferLoading ?? data.exposeToContext === false;
  if (deferred && !namespace)
    throw Error("deferred dynamic tool must include a namespace: " + name);
  return {
    type: "function",
    name,
    description: string(data.description),
    inputSchema: schema(data.inputSchema),
    ...(data.outputSchema == null
      ? {}
      : { outputSchema: data.outputSchema as JsonValue }),
    ...(deferred ? { deferLoading: true } : {}),
  };
}

export function dynamicCatalog(input: unknown): DynamicToolSpec[] {
  if (input == null) return [];
  if (!Array.isArray(input)) throw Error("expected dynamicTools array");
  const entries = input.map(object);
  const legacy = entries.every((x) => !("type" in x));
  const tools: DynamicToolSpec[] = [];
  const names = new Set<string>();
  const groups = new Map<
    string,
    Extract<DynamicToolSpec, { type: "namespace" }>
  >();
  for (const data of entries) {
    if (data.type === "namespace" || (legacy && data.namespace != null)) {
      if (!legacy && ("namespace" in data || "exposeToContext" in data))
        throw Error(
          "dynamic tools must use either canonical or legacy format consistently",
        );
      const name = identifier(legacy ? data.namespace : data.name, true);
      let group = groups.get(name);
      if (group && !legacy)
        throw Error("duplicate dynamic tool namespace: " + name);
      if (!group) {
        const description = legacy ? "" : string(data.description);
        if (Array.from(description).length > 1024)
          throw Error("dynamic tool namespace description is too long");
        group = { type: "namespace", name, description, tools: [] };
        groups.set(name, group);
        tools.push(group);
      }
      const children = legacy ? [data] : data.tools;
      if (!Array.isArray(children) || !children.length)
        throw Error("dynamic tool namespace must contain at least one tool");
      const seen = new Set(group.tools.map((t) => t.name));
      for (const child of children) {
        const tool = fn(object(child), true, legacy);
        group.tools.push(collect(seen, tool.name, tool));
      }
    } else {
      const tool = fn(data, false, legacy);
      tools.push(collect(names, tool.name, tool));
    }
  }
  return tools;
}

const plain = (text: string): OutputItem => ({ type: "inputText", text });
interface Decoded {
  success: boolean;
  items: OutputItem[];
  value?: unknown;
}
function problem(message: string, structured = false): Decoded {
  return {
    success: false,
    items: [plain(message)],
    value: structured
      ? { content: [{ type: "text", text: message }], isError: true }
      : message,
  };
}
function decode(value: Dict): Decoded {
  const fail = () =>
    problem(
      "dynamic tool response was invalid",
      "structuredContent" in value || "errorMessage" in value,
    );
  const success = value.success;
  if (typeof value.errorMessage === "string" && success !== true)
    return problem(value.errorMessage, true);
  if (typeof success !== "boolean") return fail();
  if (Array.isArray(value.contentItems)) {
    const items: OutputItem[] = [];
    for (const item of value.contentItems) {
      if (!record(item)) return fail();
      if (item.type === "inputText" && typeof item.text === "string")
        items.push(plain(item.text));
      else if (
        item.type === "inputImage" &&
        typeof item.imageUrl === "string"
      ) {
        if (
          !/^data:image\/(?:png|jpe?g|gif|webp);base64,[\da-z+/]+=*$/i.test(
            item.imageUrl,
          )
        )
          return problem(
            "remote image URLs are not supported; use an inline data URL instead",
          );
        items.push({ type: "inputImage", imageUrl: item.imageUrl });
      } else if (
        item.type === "inputAudio" &&
        typeof item.audioUrl === "string"
      ) {
        if (!/^data:audio\/[\w.+-]+;base64,[\da-z+/]+=*$/i.test(item.audioUrl))
          return problem("audio URLs must use an inline data URL");
        items.push({ type: "inputAudio", audioUrl: item.audioUrl });
      } else return fail();
    }
    return { success, items };
  }
  if (Object.hasOwn(value, "structuredContent")) {
    const text = JSON.stringify(value.structuredContent);
    return {
      success,
      items: [plain(text)],
      value: {
        content: [{ type: "text", text }],
        structuredContent: value.structuredContent,
        isError: !success,
      },
    };
  }
  return fail();
}

function content(item: OutputItem): Content {
  switch (item.type) {
    case "inputText":
      return { type: "input_text", text: item.text };
    case "inputImage":
      return { type: "input_image", image_url: item.imageUrl };
    case "inputAudio":
      return { type: "input_audio", audio_url: item.audioUrl };
  }
}

export function dynamicTools(turn: Turn): Definition[] {
  if (
    !turn.ui.dynamic ||
    turn.state.path !== "/root" ||
    turn.options.memoryFor ||
    turn.options.reviewerFor ||
    turn.options.codeReviewFor
  )
    return [];
  function definition(
    tool: FunctionTool,
    namespace?: string,
    description?: string,
  ): Definition {
    const name =
      namespace && turn.code ? namespace + "__" + tool.name : tool.name;
    return {
      spec: {
        type: "function",
        name,
        description: tool.description,
        strict: false,
        parameters: tool.inputSchema,
      },
      namespace: turn.code ? undefined : namespace,
      namespaceDescription: description,
      deferred: !turn.code && !!tool.deferLoading,
      run: async (input, inv) => {
        const request = {
          threadId: turn.history.id,
          turnId: turn.id,
          callId: inv.callId,
          namespace: namespace ?? null,
          tool: tool.name,
          arguments: input as JsonValue,
          supportedResultFormat: "structuredContent" as const,
        };
        const item = {
          id: turn.next(),
          type: "dynamic_tool_call",
          namespace: request.namespace,
          tool: tool.name,
          arguments: input,
        };
        turn.item("item.started", item, inv.callId);
        if (turn.settings.memories?.disable_on_external_context)
          turn.history.excludeMemory();
        let result: Decoded;
        try {
          result = decode(await turn.ui.dynamic!(request, inv.signal));
        } catch {
          result = problem("dynamic tool request failed");
        }
        turn.item(
          "item.completed",
          { ...item, success: result.success, contentItems: result.items },
          inv.callId,
        );
        inv.signal.throwIfAborted();
        const [first] = result.items;
        const output =
          result.items.length === 1 && first?.type === "inputText"
            ? first.text
            : result.items.map(content);
        return { output, value: result.value ?? output };
      },
    };
  }
  return (turn.options.dynamicTools ?? []).flatMap((spec) =>
    spec.type === "function"
      ? [definition(spec)]
      : spec.tools.map((tool) => definition(tool, spec.name, spec.description)),
  );
}
