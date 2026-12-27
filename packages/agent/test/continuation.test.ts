import { expect, it } from "vitest";
import { websocketFrame, forgetResponse } from "../src/loop/continuation.ts";
import type { Dict } from "../src/types.ts";

const call = { type: "function_call", call_id: "a", name: "plan" };
const output = { type: "function_call_output", call_id: "a", output: "ok" };
const request = (id: string, extra: Dict[] = []) => ({
  model: "a",
  tools: [{ name: "plan" }],
  client_metadata: { turn_id: id },
  input: [
    { type: "message", role: "developer", id, content: ["base"] },
    { type: "message", role: "user", id: "1", content: ["test"] },
    ...extra,
  ] as Dict[],
});

it("includes previous output in the prefix, reuses only initial IDs and consumes each cursor once", () => {
  const owner = {};
  websocketFrame(owner, request("first"), 1).completed("resp1", [call]);
  const next = request("second", [call, output]);
  const { params } = websocketFrame(owner, next, 1);
  expect(params.continuation).toEqual({ response_id: "resp1", offset: 3 });
  expect(params.request.input[0]?.id).toBe("first");
  expect(params.request.client_metadata).toEqual({ turn_id: "second" });
  expect(websocketFrame(owner, next, 1).params.continuation).toBeUndefined();
});
it("allows an empty delta when an unfinished turn needs more generation", () => {
  const owner = {};
  websocketFrame(owner, request("a"), 1).completed("r1", []);
  expect(websocketFrame(owner, request("b"), 1).params.continuation).toEqual({
    response_id: "r1",
    offset: 2,
  });
});
it("resends on settings, instruction, history or receipt changes and never crosses histories", () => {
  const owner = {};
  const original = request("first", [call, output]);
  const changes = [
    (r: typeof original) => {
      r.model = "new";
    },
    (r: typeof original) => {
      r.tools = [];
    },
    (r: typeof original) => {
      r.input[0]!.content = ["changed"];
    },
    (r: typeof original) => {
      r.input[1]!.id = "changed";
    },
    (r: typeof original) => {
      r.input.pop();
    },
    (r: typeof original) => {
      r.input[3]!.output = "changed";
    },
  ];
  for (const change of changes) {
    const r = structuredClone(original);
    websocketFrame(owner, r, 1).completed("resp1", []);
    change(r);
    expect(websocketFrame(owner, r, 1).params.continuation).toBeUndefined();
  }
  websocketFrame(owner, original, 1).completed("resp1", []);
  expect(websocketFrame({}, original, 1).params.continuation).toBeUndefined();
  forgetResponse(owner);
  expect(
    websocketFrame(owner, original, 1).params.continuation,
  ).toBeUndefined();
});
