"""Local user commands, separate from a model's exec_command path."""
import re
import threading
import time
import unittest

from app_server import Editor
from history import model
from parity import BIN, REFERENCE
from responses import Api, function, message, sse
from tui import Tty, users

METHOD = "thread/shellCommand"
DELTA = "item/commandExecution/outputDelta"


def trace(binary):
    with Api(model) as api, Editor(api, binary) as e:
        e.initialize()
        tid = e.start()
        out = []
        for text in ["printf from_user | tr a-z A-Z", "printf local_error >&2; exit 3"]:
            before = len(e.frames)
            assert e.call(METHOD, threadId=tid, command="  " + text + "  ") == {}
            done = e.complete()
            events = e.frames[before:]
            start, end = [f["params"]["item"] for f in events
                          if f.get("method") in ("item/started", "item/completed")]
            assert start["id"] == end["id"]
            assert start["status"] == "inProgress" and start["aggregatedOutput"] is None
            assert end["source"] == "userShell" and end["cwd"] == str(api.ws)
            deltas = [f["params"] for f in events if f.get("method") == DELTA]
            assert all((d["threadId"], d["turnId"], d["itemId"]) ==
                       (tid, done["id"], end["id"]) for d in deltas)
            assert "".join(d["delta"] for d in deltas) == end["aggregatedOutput"]
            out.append((done["itemsView"], [f["method"] for f in events
                        if f.get("method", "").startswith(("turn/", "item/"))],
                        {k: end[k] for k in ("type", "command", "status", "exitCode",
                                              "source", "aggregatedOutput")}))
        for params, code in [(dict(command="  "), -32600), (dict(command="true", timeoutMs=-2), -32602)]:
            out.append(e.call(METHOD, threadId=tid, expected_error=code, **params)["message"])
        saved = e.call("thread/read", threadId=tid, includeTurns=True)["thread"]
        assert [t["items"][0]["source"] for t in saved["turns"]] == ["userShell"] * 2
        assert not api.requests
        e.turn(tid, "explain")
        e.complete()
        out.extend(re.sub(r"Duration: \d+\.\d{4} seconds", "Duration: N seconds", c)
                   for c in users(api.requests[-1]) if c.startswith("<user_shell_command>"))
        return out


def active_trace(binary):
    gate, sampling = threading.Event(), threading.Event()
    def blocked(req, n):
        if n == 1:
            sampling.set()
            gate.wait(15)
        return model(req, n)
    with Api(blocked) as api, Editor(api, binary) as e:
        e.initialize()
        tid = e.start()
        primary = e.turn(tid, "original prompt")
        try:
            assert sampling.wait(10)
            before = len(e.frames)
            e.call(METHOD, threadId=tid, command="printf attached")
            if binary == BIN:
                assert not any(f.get("method") == "item/started" and
                               f["params"]["item"]["type"] == "commandExecution"
                               for f in e.frames[before:])
            while True:
                end = e.wait("item/completed")["params"]
                if end["item"]["type"] == "commandExecution":
                    break
            assert end["turnId"] == primary
        finally:
            gate.set()
        assert e.complete()["id"] == primary
        turns = e.call("thread/read", threadId=tid, includeTurns=True)["thread"]["turns"]
        return ([f["method"] for f in e.frames if f.get("method") in ("turn/started", "turn/completed")],
                [(t["status"], [i["type"] for i in t["items"]]) for t in turns],
                ["printf attached" in "\n".join(users(req)) for req in api.requests])


class UserShell(unittest.TestCase):
    def test_auxiliary_command_in_active_model_turn(self):
        expected = active_trace(REFERENCE)
        self.assertEqual(expected[0], ["turn/started", "turn/completed"])
        self.assertEqual(expected[-1], [False, True])
        self.assertEqual(active_trace(BIN), expected)

    def test_tty_auxiliary_confirmation_is_bound_to_original_turn(self):
        for late in (True, False):
            gate = threading.Event()
            def blocked(req, n):
                if n == 1:
                    gate.wait(15)
                return model(req, n)
            with self.subTest(late=late), Api(blocked) as api, Tty(api) as ui:
                ui.expect("开始编程对话")
                ui.send("first\r")
                ui.expect("补充当前任务")
                try:
                    ui.send("!printf local > touched; printf visible | tr a-z A-Z\r")
                    ui.expect("直接执行本地命令")
                    if not late:
                        ui.send("yes\r")
                        ui.expect("VISIBLE")
                finally:
                    gate.set()
                if late:
                    # No modal can grant rights to a command for an expired turn.
                    # A task_complete checkpoint precedes the synchronous UI event.
                    deadline = time.monotonic() + 8
                    while not any('"task_complete"' in p.read_text()
                                  for p in (api.codex / "sessions").rglob("*.jsonl")):
                        self.assertLess(time.monotonic(), deadline)
                        time.sleep(.025)
                    ui.send("yes\r")
                    ui.expect("原回合已结束")
                else:
                    ui.expect("reply 2")
                    self.assertIn("VISIBLE", "\n".join(users(api.requests[1])))
                ui.exit()
                self.assertEqual((api.ws / "touched").exists(), not late)
                self.assertEqual(len(api.requests), 1 if late else 2)

    def test_command_stream_result_and_context_match_release(self):
        expected = trace(REFERENCE)
        self.assertEqual(len(expected), 6)
        self.assertEqual(trace(BIN), expected)

    def test_no_environment_timeout_and_interrupt(self):
        with Api(model) as api, Editor(api) as e:
            e.initialize(experimental=True)
            restricted = e.start(environments=[])
            e.call(METHOD, threadId=restricted, command="true", expected_error=-32600)
            tid = e.start()
            for timeout in (0, 30):
                e.call(METHOD, threadId=tid, command="sleep 30", timeoutMs=timeout)
                item = e.wait("item/completed")["params"]["item"]
                self.assertEqual((item["exitCode"], item["status"]), (-1, "failed"))
                self.assertIn("timed out", item["aggregatedOutput"])
                e.complete()
            e.call(METHOD, threadId=tid, command="printf ready; sleep 30")
            turn = e.wait(DELTA)["params"]["turnId"]
            e.call("turn/interrupt", threadId=tid, turnId=turn)
            e.complete("interrupted")
            self.assertFalse(api.requests)
            e.turn(tid, "after interruption")
            e.complete()
            self.assertIn("command aborted by user", "\n".join(users(api.requests[-1])))

    def test_user_action_does_not_change_model_sandbox_or_rerun_on_resume(self):
        def respond(req, n):
            if n == 1:
                return sse([function("exec_command", "model", cmd="printf blocked > model-result")], n)
            return sse([message("done")], n)
        with Api(respond) as api:
            with Editor(api) as e:
                e.initialize()
                tid = e.start(sandbox="read-only", approvalPolicy="never")
                e.call(METHOD, threadId=tid, command="printf ran >> user-result; printf direct")
                first = e.complete()["id"]
                self.assertEqual((api.ws / "user-result").read_text(), "ran")
            with Editor(api) as e:
                e.initialize(experimental=True)
                # A user-only shell turn has no model turn_context to resume.
                # Request a read-only model explicitly, as on the release.
                resumed = e.call("thread/resume", threadId=tid, sandbox="read-only", approvalPolicy="never")["thread"]
                self.assertEqual(resumed["turns"][0]["items"][0]["source"], "userShell")
                blank = e.call("thread/fork", threadId=tid, beforeTurnId=first)["thread"]
                self.assertEqual(blank["turns"], [])
                e.turn(tid, "now ask the model")
                e.complete()
                self.assertFalse((api.ws / "model-result").exists())
                self.assertEqual((api.ws / "user-result").read_text(), "ran")
                self.assertIn("<user_shell_command>", "\n".join(users(api.requests[0])))
                e.call("thread/revert", threadId=tid, beforeTurnId=first)
                e.turn(tid, "after revert")
                e.complete()
                self.assertNotIn("<user_shell_command>", "\n".join(users(api.requests[-1])))

    def test_inline_paste_cannot_authorize_a_local_command(self):
        with Api(model) as api, Tty(api, "--no-alt-screen") as ui:
            ui.expect("› ")
            ui.send("!printf no > denied\r")
            ui.expect("直接执行本地命令")
            ui.expect("\x1b[?2004h")
            ui.expect("› ")
            ui.send("\x1b[200~y")
            time.sleep(.05)
            ui.send("es\x1b[201~\r")
            ui.expect("手动输入答复")
            ui.expect("已取消本地命令")
            ui.expect("› ")
            ui.send("!printf ok > ran\r")
            ui.expect("直接执行本地命令")
            ui.expect("› ")
            ui.send("yes\r")
            ui.expect("退出码")
            ui.expect("› ")
            ui.send("/exit\r")
            self.assertEqual(ui.proc.wait(timeout=8), 0)
            self.assertFalse((api.ws / "denied").exists())
            self.assertEqual((api.ws / "ran").read_text(), "ok")
            self.assertFalse(api.requests)

    def test_tty_requires_explicit_local_confirmation_and_keeps_plan_text_literal(self):
        with Api(model) as api, Tty(api) as ui:
            ui.expect("开始编程对话")
            ui.send("!printf no > denied\r")
            ui.expect("直接执行本地命令")
            ui.send("\x1b[200~yes\x1b[201~")
            ui.expect("手动输入答复")
            ui.send("\r")
            ui.expect("已取消本地命令")
            self.assertFalse((api.ws / "denied").exists())
            ui.send("!printf '%s' typed | tr a-z A-Z\r")
            ui.expect("直接执行本地命令")
            ui.send("yes\r")
            ui.expect("TYPED")
            ui.idle()
            self.assertFalse(api.requests)
            ui.send("/plan !printf no > literal\r")
            ui.expect("reply 1")
            ui.exit()
            self.assertFalse((api.ws / "literal").exists())
            self.assertEqual(users(api.requests[0])[-1], "!printf no > literal")
            self.assertIn("TYPED", "\n".join(users(api.requests[0])))


if __name__ == "__main__":
    unittest.main(verbosity=2)
