import { describe, expect, it } from "vitest";
import { evidence, filename } from "../src/memories/extract.ts";
import { lookup, fragments } from "../src/memories/tools.ts";
import { render } from "../src/memories/model.ts";

const files = new Map([
  ["notes/a.md", "Rust-tool\nline2\nRust tool\n"],
  ["notes/b.md", "raw\nunrelated\nsource\n"],
  ["memory_summary.md", "index\n"],
]);
describe("Codex memory workers", () => {
  it("keeps user evidence ahead of old output and excludes hidden reasoning", () => {
    const record = (type: string, payload: Record<string, unknown>) => ({
      type,
      payload,
    });
    const selected = evidence(
      [
        record("response_item", {
          type: "function_call_output",
          output: "x".repeat(1024),
        }),
        record("response_item", {
          type: "reasoning",
          encrypted_content: "omit",
        }),
        record("response_item", {
          type: "message",
          role: "user",
          content: [
            { type: "input_text", text: "实际需求" },
            { type: "input_image", image_url: "private" },
          ],
        }),
        record("event_msg", {
          type: "task_complete",
          last_agent_message: "duplicate",
        }),
      ],
      96,
    );
    expect(selected).toContain("实际需求");
    expect(selected).not.toMatch(/xxxx|private|duplicate|encrypted/);
  });
  it("splits at UTF-8 boundaries and renders context exactly once", () => {
    const input = "中文🪄数据".repeat(4096);
    const result = [...fragments(input)];
    expect(result.every((s) => Buffer.byteLength(s) <= 8900)).toBe(true);
    expect(result.join("")).toBe(input);
    expect(
      render("{{ source }} {{ name }}", { source: "{{ name }}", name: "OK" }),
    ).toBe("{{ name }} OK");
    expect(filename("00000000-0000-7000-abcd-00000000003e", "../Demo#")).toBe(
      "rollout_summaries/1970-01-01T00-00-00-0010-___demo.md",
    );
  });
  it("isolates hidden metadata and enforces pagination", () => {
    expect(lookup(files, "list", { max_results: 1 })).toMatchObject({
      next_cursor: "1",
      truncated: true,
    });
    expect(lookup(files, "list", { cursor: "1" })).toMatchObject({
      entries: [{ path: "notes", entry_type: "directory" }],
    });
    for (const path of [
      "/",
      "/etc",
      "../config.toml",
      ".state.sqlite",
      "notes/../a.md",
    ])
      expect(() => lookup(files, "list", { path })).toThrow();
    expect(() =>
      lookup(files, "read", { path: "notes/a.md", line_offset: 0 }),
    ).toThrow();
    expect(
      lookup(files, "read", {
        path: "notes/b.md",
        line_offset: 2,
        max_lines: 1,
      }),
    ).toMatchObject({ content: "unrelated\n", truncated: true });
  });
  it("matches normalized text and respects all-within-lines boundaries", () => {
    const search = {
      queries: ["rust_tool"],
      normalized: true,
      case_sensitive: false,
      max_results: 1,
    };
    expect(lookup(files, "search", search)).toMatchObject({
      matches: [{ match_line_number: 1 }],
      next_cursor: "1",
    });
    expect(lookup(files, "search", { ...search, cursor: "1" })).toMatchObject({
      matches: [{ match_line_number: 3 }],
      next_cursor: null,
    });
    const near = (n: number) =>
      lookup(files, "search", {
        queries: ["raw", "source"],
        match_mode: { type: "all_within_lines", line_count: n },
      });
    expect(near(2)).toMatchObject({ matches: [] });
    expect(near(3)).toMatchObject({
      matches: [{ path: "notes/b.md", content: "raw\nunrelated\nsource" }],
    });
  });
});
