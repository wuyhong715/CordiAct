import { describe, expect, it } from "vitest";
import {
  PromptSectionAssembler,
  type Content,
  type InputItem,
} from "../src/index.ts";

const text = (value: string): Content => ({ type: "input_text", text: value });
const message = (
  role: "developer" | "user",
  ...content: Content[]
): InputItem => ({
  type: "message",
  id: `${role}-${content.length}-${content
    .map((part) => (part.type === "input_text" ? part.text : ""))
    .join("-")}`,
  role,
  content,
});

describe("prompt section assembler", () => {
  it("keeps explicit order and merges compatible sections", () => {
    const assembler = new PromptSectionAssembler(message);
    assembler
      .add({
        id: "environment",
        role: "user",
        mergeKey: "user",
        order: 30,
        content: [text("environment")],
      })
      .add({
        id: "base",
        role: "developer",
        mergeKey: "base",
        order: 10,
        content: [text("base")],
      })
      .add({
        id: "skills",
        role: "developer",
        mergeKey: "developer",
        order: 20,
        content: [text("skills")],
      })
      .add({
        id: "permissions",
        role: "developer",
        mergeKey: "developer",
        order: 20,
        content: [text("permissions")],
      });
    expect(assembler.ids()).toEqual([
      "base",
      "skills",
      "permissions",
      "environment",
    ]);
    expect(
      assembler
        .assemble()
        .map((item) =>
          item.content?.map((part) =>
            part.type === "input_text" ? part.text : "",
          ),
        ),
    ).toEqual([["base"], ["skills", "permissions"], ["environment"]]);
  });

  it("rejects duplicate ids and supports removal", () => {
    const assembler = new PromptSectionAssembler(message);
    assembler.add({
      id: "base",
      role: "developer",
      mergeKey: "base",
      order: 1,
      content: [text("base")],
    });
    expect(() =>
      assembler.add({
        id: "base",
        role: "developer",
        mergeKey: "base",
        order: 2,
        content: [text("duplicate")],
      }),
    ).toThrow("duplicate");
    expect(assembler.remove("base")).toBe(true);
    expect(assembler.assemble()).toEqual([]);
  });
});
