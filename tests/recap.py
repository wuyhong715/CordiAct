"""Isolated, non-persistent Codex /recap requests on both terminal paths."""
import json
import threading
import unittest

from responses import function, message, sse
from tui import Api, ROOT, Tty, reply, users


def prefix():
    src = (ROOT / ".upstream/codex-rs/context-fragments/src/recap_prompt.rs").read_text()
    return src.split('const PROMPT_PREFIX: &str = r#"', 1)[1].split('"#;', 1)[0]


def generated(n):
    return sse([message(json.dumps(dict(summary="已经完成检查", next_action="补充测试")))], n)


class Recap(unittest.TestCase):
    def test_release_prompt_and_no_environment_or_history_leak(self):
        def respond(req, n):
            return generated(n) if n == 2 else reply(req, n)
        with Api(respond) as api:
            (api.ws / "AGENTS.md").write_text("project-instructions-123")
            with Tty(api, "-o", "answer.txt") as ui:
                ui.expect("开始编程对话")
                ui.send("/recap\r")
                ui.expect("还没有可供回顾的对话")
                self.assertFalse(api.requests)
                ui.send("主问题\r")
                ui.expect("中文回答1")
                ui.idle()
                ui.send("!printf command-only-marker\r")
                ui.expect("直接执行本地命令")
                ui.send("yes\r")
                ui.expect("command-only-marker")
                ui.idle()
                ui.send("/recap\r")
                ui.expect("会话回顾")
                ui.expect("已经完成检查")
                ui.expect("下一步")
                ui.expect("补充测试")
                ui.idle()
                self.assertEqual((api.ws / "answer.txt").read_text().strip(), "中文回答1")
                ui.send("follow-up\r")
                ui.expect("中文回答3")
                ui.exit()
            main, recap, follow = api.requests
            self.assertEqual(users(recap), [prefix() + "User: 主问题\n\nAssistant: 中文回答1"])
            self.assertIn("project-instructions-123", str(main))
            self.assertNotIn("project-instructions-123", str(recap))
            self.assertNotIn("command-only-marker", str(recap))
            self.assertIn("command-only-marker", str(follow))
            self.assertNotIn("已经完成检查", str(follow))
            self.assertEqual(recap.get("tools", []), [])
            self.assertNotEqual(recap["prompt_cache_key"], main["prompt_cache_key"])
            self.assertEqual(follow["prompt_cache_key"], main["prompt_cache_key"])
            schema = recap["text"]["format"]["schema"]
            self.assertEqual(schema["required"], ["summary", "next_action"])
            self.assertEqual(schema["properties"]["summary"]["maxLength"], 700)
            self.assertEqual(schema["properties"]["next_action"]["maxLength"], 200)
            paths = list((api.codex / "sessions").rglob("*.jsonl"))
            self.assertEqual(len(paths), 1)
            self.assertNotIn("已经完成检查", paths[0].read_text())
            self.assertNotIn("Write a brief catch-up", paths[0].read_text())

    def test_invalid_recap_never_dispatches_tools_or_displays_raw_wire_data(self):
        def respond(req, n):
            if n == 2:
                return sse([function("exec_command", "no", cmd="touch invalid-tool")], n)
            if n == 3:
                return sse([message('{"summary":"secret-malformed-value"}')], n)
            if n == 4:
                return sse([message("x" * 8193)], n)
            return reply(req, n)
        with Api(respond) as api, Tty(api, "--no-alt-screen", "--ephemeral") as ui:
            ui.expect("› ")
            ui.send("ordinary\r")
            ui.expect("中文回答1")
            for error in ["临时请求返回了不允许的操作", "模型未返回有效的会话回顾", "临时请求的回复过长"]:
                ui.expect("› ")
                ui.send("/recap\r")
                ui.expect(error)
            ui.expect("› ")
            ui.send("still usable\r")
            ui.expect("中文回答5")
            ui.expect("› ")
            ui.send("/exit\r")
            self.assertEqual(ui.proc.wait(timeout=8), 0)
            self.assertNotIn(b"secret-malformed-value", ui.raw)
            self.assertFalse((api.ws / "invalid-tool").exists())
            self.assertFalse(list((api.codex / "sessions").rglob("*.jsonl")))
            self.assertIn("ordinary", users(api.requests[-1]))
            self.assertNotIn("secret-malformed-value", str(api.requests[-1]))

    def test_cancel_in_progress_does_not_reissue_or_advance_main_turn(self):
        started = threading.Event()
        release = threading.Event()
        def respond(req, n):
            if n == 2:
                started.set()
                release.wait(12)
                return generated(n)
            return reply(req, n)
        with Api(respond) as api, Tty(api) as ui:
            ui.expect("开始编程对话")
            ui.send("initial\r")
            ui.expect("中文回答1")
            ui.idle()
            ui.send("/recap\r")
            try:
                self.assertTrue(started.wait(8))
                ui.expect("正在生成回顾")
                ui.send("\x1b")
                ui.expect("已取消会话回顾")
            finally:
                release.set()
            ui.send("after cancel\r")
            ui.expect("中文回答3")
            ui.exit()
            self.assertEqual(len(api.requests), 3)
            self.assertEqual(users(api.requests[2])[-2:], ["initial", "after cancel"])
            self.assertNotIn("已经完成检查".encode(), ui.raw)


if __name__ == "__main__":
    unittest.main(verbosity=2)
