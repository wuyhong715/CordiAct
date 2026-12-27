import { expect, it } from "vitest";
import { PlanParser, proposalParts } from "../src/loop/proposal.ts";
import { withoutChecklist } from "../src/loop/collaboration.ts";

it("handles plan delimiters across every split including CRLF", () => {
  const source =
    "  Before 🧭\r\n  <proposed_plan> \r\n第 1 步\r\n- Test\r\n\t</proposed_plan>   \r\nAfter";
  const expected = {
    visible: "  Before 🧭\r\nAfter",
    plan: "第 1 步\r\n- Test\r\n",
  };
  expect(proposalParts(source)).toEqual(expected);
  for (let i = 0; i <= source.length; i++) {
    const parser = new PlanParser();
    const segments = [
      ...parser.push(source.slice(0, i)),
      ...parser.push(source.slice(i)),
      ...parser.push("", true),
    ];
    const value = (kind: string) =>
      segments
        .filter((s) => s.kind === kind)
        .map((s) => s.value)
        .join("");
    expect(value("text")).toEqual(expected.visible);
    expect(value("plan")).toEqual(expected.plan);
    expect(
      segments
        .filter((s) => s.kind === "start" || s.kind === "end")
        .map((s) => s.kind),
    ).toEqual(["start", "end"]);
  }
});
it("preserves inline tags, incl. an unfinished closing tag, and keeps the final proposal", () => {
  const example = "Example <proposed_plan>text</proposed_plan>";
  expect(proposalParts(example)).toEqual({ visible: example, plan: undefined });
  expect(
    proposalParts(
      "<proposed_plan>\none\n</proposed_plan>\n<proposed_plan>\ntwo\n</proposed_",
    ),
  ).toEqual({ visible: "", plan: "two\n</proposed_" });
});
it("omits only Codex checklist sections", () => {
  const plain = "## Planning\nThink it through.\n";
  const tail = "## Rules\nVerify.\n";
  expect(
    withoutChecklist(
      plain + "## Plan Mode vs update_plan tool\nHidden\n" + tail,
    ),
  ).toEqual(plain + tail);
  expect(
    withoutChecklist(
      "- Use the plan tool for progress\n  - update often\nProgress visibility:\nIf update_plan is available, use it.\n\n" +
        tail,
    ),
  ).toEqual(tail);
});
