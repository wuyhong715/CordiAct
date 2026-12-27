import { describe, expect, it } from "vitest";
import { skillLines, type Skill } from "../src/loop/skills.ts";

function fixture(name: string, description = "描述".repeat(60)): Skill {
  return {
    name,
    description,
    path: "/skills/" + name + "/SKILL.md",
    enabled: true,
    scope: "user",
  };
}
const cost = (rows: string[]) =>
  rows.reduce(
    (total, row) => total + Math.ceil(Buffer.byteLength(row + "\n") / 4),
    0,
  );

describe("local skill metadata budget", () => {
  it("reserves every locator before fairly sharing the description budget", () => {
    const pair = [fixture("aa"), fixture("bb")];
    const full = skillLines(pair, 128000);
    expect(full[0]).toContain("描述".repeat(60));
    const rows = skillLines(pair, 128000, 45);
    expect(rows).toHaveLength(2);
    const [first, second] = rows.map(
      (row) => row.match(/[描述]/g)?.length ?? 0,
    );
    // 92 and 86 UTF-8 bytes (including newline) cost 23 and 22 tokens.
    // The 19th scalar fits in an already allocated four-byte unit.
    expect([first, second]).toEqual([19, 17]);
    expect(cost(rows)).toBeLessThanOrEqual(45);
    expect(rows.join("")).not.toContain("\ufffd");
    expect(skillLines(pair, 2250)).toEqual(rows);
  });
  it("omits entries that cannot fit and caps configured budgets", () => {
    expect(skillLines([fixture("test")], 1000, 1)).toEqual([]);
    const rows = skillLines([fixture("a"), fixture("b")], 8000, 11);
    expect(rows).toEqual(["- a: (file: /skills/a/SKILL.md)"]);
    const huge = Array.from({ length: 60 }, (_, n) =>
      fixture(String(n), "x".repeat(2000)),
    );
    expect(cost(skillLines(huge, 1000000, 9999999))).toBeLessThanOrEqual(10000);
    expect(skillLines([huge[0]!], 128000)[0]).toContain(
      "x".repeat(1021) + "...",
    );
  });
});
