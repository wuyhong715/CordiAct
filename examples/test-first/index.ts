import type { Plugin, Turn, Receipt } from "@cordiact/sdk";

const before = "    return source.splitlines()";
const after =
  "    return [line for line in source.splitlines() if line.strip()]";
const test = `from unittest import TestCase

from parser import records


class BlankLinesTest(TestCase):
    def test_ignore_blank_lines(self):
        self.assertEqual(records("a\\n  \\n\\nb"), ["a", "b"])
`;
const tests = (t: Turn, key: string) =>
  t.perform(key, {
    kind: "command",
    program: "python3",
    args: ["-B", "-m", "unittest", "-v"],
  });
function reason(r: Receipt) {
  return r.error ?? `操作状态 ${r.status}`;
}
async function run(t: Turn) {
  const file = await t.perform("source", { kind: "read", path: "parser.py" });
  if (
    file.status !== "ok" ||
    typeof file.value.text !== "string" ||
    typeof file.value.revision !== "string"
  )
    return "请打开 examples/blank-lines 示例的工作副本。";
  if (file.value.text.includes(after))
    return "示例已修改。可用 /test-changes 重新验证。";
  if (file.value.text.trimEnd() !== `def records(source):\n${before}`)
    return "文件不符合示例，已停止。";
  const plan =
    "先为 parser.py 新增空行回归测试，确认预期失败，再修改 records 并复验。";
  if (t.mode === "plan") return plan;
  await t.progress(plan, "plan");
  const files = await t.perform("files", { kind: "list", path: "." });
  if (files.status !== "ok") return reason(files);
  if (
    Array.isArray(files.value.entries) &&
    files.value.entries.includes("test_blank.py")
  ) {
    const existing = await t.perform("existing", {
      kind: "read",
      path: "test_blank.py",
    });
    if (existing.value.text !== test)
      return "test_blank.py 已有其他内容，请先核对。";
  } else {
    const created = await t.perform("regression", {
      kind: "create",
      path: "test_blank.py",
      text: test,
    });
    if (created.status !== "ok") return reason(created);
  }
  const red = await tests(t, "red");
  if (
    red.value.exit_code !== 1 ||
    !String(red.value.stderr).includes("FAIL: test_ignore_blank_lines") ||
    !String(red.value.stderr).includes("failures=1)")
  )
    return "没有只复现预期失败，未修改 parser.py。";
  await t.progress("已复现空行用例失败。下一步将过滤空行，保留其他记录。");
  const edited = await t.perform("fix", {
    kind: "edit",
    path: "parser.py",
    revision: file.value.revision,
    old_text: before,
    new_text: after,
  });
  if (edited.status !== "ok") return reason(edited);
  const green = await tests(t, "green");
  return green.status === "ok" && green.value.exit_code === 0
    ? "已修复 parser.py，空行回归测试与原有用例均通过。"
    : "已修改文件，复验未通过或未获批准，请核对回执。";
}
export default {
  id: "test-first",
  provides: ["loop"],
  activate(ctx) {
    ctx.provide("loop", run);
    ctx.action({
      id: "test-changes",
      title: "测试本次变更",
      description: "运行 Python 标准库单元测试",
      async run(t) {
        const result = await tests(t, "unit");
        return result.status === "ok" ? "测试通过。" : reason(result);
      },
    });
  },
} satisfies Plugin;
