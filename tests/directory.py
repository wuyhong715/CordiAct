"""Working directory transitions on a live terminal, with isolated local roots."""
import json
import threading
import unittest

from tui import Api, BIN, Tty, function, reply, sse, users


class Directory(unittest.TestCase):
    def test_saved_fork_replaces_host_project_files_and_writable_roots(self):
        def model(req, n):
            if n == 2:
                return sse([function("exec_command", "cwd", cmd="pwd; printf ok > written")], n)
            return reply(req, n)
        with Api(model) as api:
            dest = api.ws / "source dir"
            dest.mkdir()
            (dest / "AGENTS.md").write_text("DESTINATION-RULE")
            extra = api.tmp / "extra"
            extra.mkdir()
            with Tty(api, "-s", "workspace-write", "-a", "never", "--add-dir", "../extra") as ui:
                ui.expect("开始编程对话")
                ui.send("original question\r")
                ui.expect("中文回答1")
                ui.idle()
                ui.send("/cd source dir\r")
                ui.expect("工作目录已切换")
                ui.send("after directory change\r")
                ui.expect("中文回答3")
                ui.exit()
            before, after, result = api.requests
            self.assertNotEqual(before["prompt_cache_key"], after["prompt_cache_key"])
            self.assertEqual(users(after)[-2:], ["original question", "after directory change"])
            self.assertNotIn("DESTINATION-RULE", str(before["input"]))
            self.assertIn("DESTINATION-RULE", str(after["input"]))
            environment = next(c for c in users(after) if "<environment_context>" in c)
            self.assertIn(f"<cwd>{dest}</cwd>", environment)
            self.assertIn(f"<root>{extra}</root>", environment)
            self.assertNotIn(f"<root>{api.ws}</root>", environment)
            self.assertIn(str(dest), result["input"][-1]["output"])
            self.assertEqual((dest / "written").read_text(), "ok")
            self.assertFalse((api.ws / "written").exists())
            logs = list((api.codex / "sessions").rglob("*.jsonl"))
            self.assertEqual(len(logs), 2)
            old = next(p for p in logs if before["prompt_cache_key"] in p.name)
            self.assertNotIn("after directory change", old.read_text())
            api.run(BIN, "exec", "-C", str(dest), "resume", "--last", "resume new")
            self.assertIn("after directory change", users(api.requests[-1]))
            api.run(BIN, "exec", "resume", "--last", "resume old")
            self.assertNotIn("after directory change", users(api.requests[-1]))

    def test_untrusted_target_and_cancellation_keep_trust_explicit(self):
        with Api(reply) as api, Tty(api) as ui:
            target = api.tmp / "untrusted"
            target.mkdir()
            (target / "AGENTS.md").write_text("UNTRUSTED-RULE")
            before = (api.codex / "config.toml").read_text()
            ui.expect("开始编程对话")
            ui.send("/cd ../untrusted\r")
            ui.expect("输入 yes 切换")
            ui.send("\r")
            ui.expect("已留在原目录")
            ui.send("/pwd\r")
            ui.expect(str(api.ws))
            ui.send("/cd ../untrusted\r")
            ui.expect("输入 yes 切换")
            ui.send("yes\r")
            ui.expect("工作目录已切换")
            ui.send("start in new folder\r")
            ui.expect("中文回答1")
            self.assertNotIn("UNTRUSTED-RULE", str(api.requests[0]["input"]))
            self.assertIn(f"<cwd>{target}</cwd>", str(api.requests[0]["input"]))
            ui.idle()
            ui.send("/cd ../project\r")
            ui.expect("工作目录已切换")
            ui.send("return to project\r")
            ui.expect("中文回答2")
            ui.exit()
            self.assertEqual(before, (api.codex / "config.toml").read_text())
            self.assertEqual(len(list((api.codex / "sessions").rglob("*.jsonl"))), 2)
            self.assertIn(f"<cwd>{api.ws}</cwd>", str(api.requests[1]["input"]))

    def test_block_live_turn_and_owned_terminal(self):
        gate = threading.Event()
        def model(req, n):
            if n == 1:
                gate.wait(10)
                return sse([function("exec_command", "cmd", cmd="sleep 45", yield_time_ms=50)], n)
            return reply(req, n)
        with Api(model) as api, Tty(api) as ui:
            (api.ws / "dest").mkdir()
            ui.expect("开始编程对话")
            ui.send("start terminal\r")
            ui.expect("补充当前任务")
            try:
                ui.send("/cd dest\r")
                ui.expect("请等待主会话空闲")
                ui.send("\x15")
            finally:
                gate.set()
            ui.expect("中文回答2")
            ui.idle()
            ui.send("/cd dest\r")
            ui.expect("存在后台终端")
            ui.send("/stop\r")
            ui.expect("已停止当前会话")
            ui.send("/cd dest\r")
            ui.expect("工作目录已切换")
            ui.exit()

    def test_ephemeral_and_invalid_destination_never_replace_current(self):
        with Api(reply) as api, Tty(api, "--ephemeral") as ui:
            (api.ws / "plain").write_text("file")
            ui.expect("开始编程对话")
            ui.send("/cd plain\r")
            ui.expect("目标路径不是目录")
            ui.send("/cd\r")
            ui.expect("可保存的主会话")
            ui.send("still here\r")
            ui.expect("中文回答1")
            ui.exit()
            self.assertIn(f"<cwd>{api.ws}</cwd>", json.dumps(api.requests[0]["input"]))
            self.assertFalse(list((api.codex / "sessions").rglob("*.jsonl")))


if __name__ == "__main__":
    unittest.main(verbosity=2)
