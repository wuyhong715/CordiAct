"""Temporary TUI forks use the policy and boundary from the pinned Rust release."""
import json
import re
import threading
import unittest

from tui import Api, ROOT, Tty, reply, users


def policy():
    src = (ROOT / ".upstream/codex-rs/context-fragments/src/side_conversation.rs").read_text()
    def raw(name):
        return src.split(f'const {name}: &str = r#"', 1)[1].split('"#;', 1)[0]
    suffix = json.loads(re.search(r'instructions\.push_str\(("[^\n]+")\);', src)[1])
    return (raw("SIDE_DEVELOPER_INSTRUCTIONS") + suffix,
            "Side conversation boundary.\n\n" + raw("SIDE_BOUNDARY_PROMPT"))


def parts(request, role):
    return [c.get("text") for m in request["input"] if m.get("role") == role
            for c in m["content"] if "text" in c]


class SideChat(unittest.TestCase):
    def test_policy_inheritance_compaction_and_isolation(self):
        developer, boundary = policy()
        with Api(reply) as api, Tty(api, "-o", "last.txt") as ui:
            ui.expect("开始编程对话")
            ui.send("main question\r")
            ui.expect("中文回答1")
            ui.idle()
            ui.send("/side private  question\r")
            ui.expect("临时旁聊")
            ui.expect("中文回答2")
            ui.idle()
            main, side = api.requests
            self.assertEqual(users(side)[-3:], ["main question", boundary, "private  question"])
            self.assertEqual(parts(side, "assistant"), ["中文回答1"])
            self.assertIn(developer, parts(side, "developer"))
            self.assertEqual(parts(side, "developer")[-1],
                             "<side_conversation>" + developer + "</side_conversation>")
            self.assertNotEqual(main["prompt_cache_key"], side["prompt_cache_key"])
            self.assertNotIn("multi_agent_v1:", str(side["input"]))
            self.assertNotIn("goals:", str(side["input"]))
            self.assertEqual((api.ws / "last.txt").read_text(), "中文回答1")
            ui.send("/fork\r")
            ui.expect("返回主会话后再操作")
            ui.send("/permissions :workspace\r")
            ui.expect("先返回主会话切换权限")
            ui.send("/compact\r")
            ui.expect("上下文已压缩")
            ui.send("a follow-up\r")
            ui.expect("中文回答4")
            ui.idle()
            self.assertEqual(users(api.requests[3]).count(boundary), 1)
            self.assertEqual(api.requests[3]["prompt_cache_key"], side["prompt_cache_key"])
            ui.send("/back\r")
            ui.expect("已返回主会话")
            ui.send("/usage\r")
            ui.expect("已用 10 输入")
            ui.send("back on task\r")
            ui.expect("中文回答5")
            ui.exit()
            resumed = api.requests[4]
            self.assertEqual(users(resumed)[-2:], ["main question", "back on task"])
            self.assertEqual(parts(resumed, "assistant"), ["中文回答1"])
            self.assertEqual(main["prompt_cache_key"], resumed["prompt_cache_key"])
            self.assertNotIn("side_conversation", str(resumed["input"]))
            logs = list((api.codex / "sessions").rglob("*.jsonl"))
            self.assertEqual(len(logs), 1)
            self.assertNotIn("private", logs[0].read_text())
            self.assertNotIn("a follow-up", logs[0].read_text())

    def test_queues_and_drafts_belong_to_the_correct_thread(self):
        gate = threading.Event()
        def model(req, n):
            if n == 1:
                gate.wait(10)
            return reply(req, n)
        with Api(model) as api, Tty(api) as ui:
            ui.expect("开始编程对话")
            ui.send("main\r")
            ui.expect("补充当前任务")
            try:
                ui.send("/btw quick question\t")
                ui.expect("已加入下一轮")
                ui.send("queued main message\t")
                ui.expect("待发送 2")
                ui.send("draft for later")
                ui.expect("draft for later")
            finally:
                gate.set()
            ui.expect("临时旁聊")
            ui.expect("中文回答2")
            ui.idle()
            self.assertEqual(users(api.requests[1])[-1], "quick question")
            ui.send("\x04")
            ui.expect("已返回主会话")
            ui.expect("中文回答3")
            ui.idle()
            self.assertEqual(users(api.requests[2])[-1], "queued main message")
            ui.send("\r")
            ui.expect("中文回答4")
            self.assertEqual(users(api.requests[3])[-1], "draft for later")
            ui.exit()

    def test_inline_empty_side_and_return(self):
        with Api(reply) as api, Tty(api, "--no-alt-screen") as ui:
            ui.expect("› ")
            ui.send("/side\r")
            ui.expect("临时旁聊")
            ui.expect("› ")
            self.assertFalse(api.requests)
            ui.send("question\r")
            ui.expect("中文回答1")
            ui.expect("› ")
            ui.send("/exit\r")
            ui.expect("已返回主会话")
            ui.expect("› ")
            ui.send("independent\r")
            ui.expect("中文回答2")
            ui.expect("› ")
            ui.send("/exit\r")
            self.assertEqual(ui.proc.wait(timeout=8), 0)
            self.assertNotIn("question", users(api.requests[1]))
            self.assertNotIn("中文回答1", parts(api.requests[1], "assistant"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
