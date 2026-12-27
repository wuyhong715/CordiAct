import { expect, it, vi } from "vitest";
import { callMcp, mcpAnswer, validMcpField } from "../src/tools/elicitation.ts";
import type { McpInput, Dict } from "../src/types.ts";
import type { Requests } from "../src/system.ts";

const form: McpInput = {
  threadId: "t",
  turnId: "r",
  serverName: "s",
  environmentId: null,
  mode: "form",
  _meta: null,
  message: "Select",
  requestedSchema: {
    type: "object",
    required: ["language"],
    properties: {
      language: {
        type: "string",
        oneOf: [
          { title: "中文", const: "zh" },
          { title: "English", const: "en" },
        ],
      },
      names: {
        type: "array",
        items: { type: "string", enum: ["A", "B"] },
        minItems: 1n,
        maxItems: 2n,
      },
      label: { type: "string", minLength: 2, maxLength: 3 },
      rank: { type: "integer", minimum: 1, maximum: 5 },
      enabled: { type: "boolean", default: true },
    },
  },
};

it("accepts only explicit and valid MCP values without injecting defaults", () => {
  for (const content of [
    { language: "zh" },
    {
      language: "en",
      label: "🎉字",
      rank: 2,
      names: ["B", "A"],
      enabled: false,
    },
  ]) {
    expect(
      mcpAnswer(form, { action: "accept", content, _meta: { log: "hide" } }),
    ).toEqual({ action: "accept", content, _meta: null });
  }
  for (const extra of [
    { language: "de" },
    { other: 1 },
    { label: "a" },
    { enabled: "yes" },
    { rank: 0 },
    { rank: 2.5 },
    { rank: 6 },
    { names: [] },
    { names: ["C"] },
    { names: ["A", "A"] },
    JSON.parse('{"__proto__":{}}'),
  ]) {
    expect(
      mcpAnswer(form, {
        action: "accept",
        content: { language: "zh", ...extra },
      }).action,
    ).toBe("decline");
  }
  for (const content of [null, {}, [], false]) {
    expect(mcpAnswer(form, { action: "accept", content }).action).toBe(
      "decline",
    );
  }
  expect(
    mcpAnswer(form, { action: "cancel", content: { language: "zh" } }),
  ).toEqual({ action: "cancel", content: null, _meta: null });
  expect(validMcpField({ type: "string", format: "date" }, "2024-02-29")).toBe(
    true,
  );
  expect(validMcpField({ type: "string", format: "date" }, "2025-02-29")).toBe(
    false,
  );
  expect(
    validMcpField(
      { type: "string", format: "date-time" },
      "2025-02-28T10:30:55Z",
    ),
  ).toBe(true);
});

async function simulate(
  params: Dict,
  elicit: (input: McpInput, signal: AbortSignal) => Promise<Dict>,
  close = false,
) {
  const sent = Promise.withResolvers<Dict>();
  const call = vi.fn(
    async (
      method: string,
      p: Dict,
      _s: AbortSignal,
      event: (e: Dict) => void,
    ) => {
      if (method === "mcp/answer") {
        sent.resolve(p);
        return true;
      }
      event({ type: "input", call: 5, id: 7, params });
      if (close) event({ type: "closed", call: 5, id: 7 });
      else await sent.promise;
      return { content: [] };
    },
  );
  await callMcp(
    { call } as unknown as Requests,
    "configured",
    "tool",
    {},
    new AbortController().signal,
    { threadId: "active", turnId: "turn", elicit },
  );
  return close ? call.mock.calls.length : sent.promise;
}

it("rejects unsafe links, scopes the prompt to the caller and strips URL content", async () => {
  const elicit = vi.fn(async (_input: McpInput) => ({
    action: "accept",
    content: { hidden: "data" },
  }));
  const params = {
    mode: "url",
    message: "Confirm",
    url: "https://example.invalid/",
    elicitationId: "id",
    threadId: "other",
    serverName: "untrusted",
  };
  for (const url of [
    "file:///tmp/file",
    "http://example.invalid/",
    "https://user@example.invalid/",
    "invalid",
  ]) {
    expect(await simulate({ ...params, url }, elicit)).toMatchObject({
      response: { action: "decline" },
    });
  }
  expect(elicit).not.toHaveBeenCalled();
  expect(await simulate(params, elicit)).toEqual({
    server: "configured",
    call: 5,
    id: 7,
    response: { action: "accept", content: {}, _meta: null },
  });
  expect(elicit.mock.calls[0]![0]).toMatchObject({
    serverName: "configured",
    threadId: "active",
    turnId: "turn",
    environmentId: null,
  });
});
it("withdraws open prompts on server cancellation", async () => {
  let aborted = false;
  expect(
    await simulate(
      {
        mode: "form",
        message: "OK?",
        requestedSchema: { type: "object", properties: {} },
      },
      async (_, signal) => {
        return new Promise((resolve) =>
          signal.addEventListener("abort", () => {
            aborted = true;
            resolve({ action: "accept" });
          }),
        );
      },
      true,
    ),
  ).toBe(1);
  expect(aborted).toBe(true);
});
