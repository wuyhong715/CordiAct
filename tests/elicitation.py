"""Server-originated MCP inputs. All values are synthetic and local."""
import json
import unittest
from pathlib import Path

from app_server import Editor
from mcp import configure, count, receipt
from parity import BIN, REFERENCE
from responses import Api, message, sse
from tui import Tty

METHOD = "mcpServer/elicitation/request"
CONTENT = {"label": "local-user-answer", "rank": 2, "pinned": False, "locale": "zh"}


def setup(api, mode="form"):
    log = configure(api)
    with (api.codex / "config.toml").open("a") as f:
        f.write("ELICIT=" + json.dumps(mode) + "\n")
    return Path(str(log) + ".reply")


def fixture(_req, n):
    return sse([count()] if n == 1 else [message("finished")], n)


def capture(binary, mode="form", action="accept", content=None, never=False):
    with Api(fixture) as api:
        replies = setup(api, mode)
        with Editor(api, binary) as e:
            e.initialize()
            tid = e.start(approvalPolicy="never" if never else "on-request")
            turn = e.turn(tid)
            params = None
            if not never:
                req = e.wait(METHOD)
                params = dict(req["params"])
                assert params.pop("threadId") == tid and params.pop("turnId") == turn
                assert params["serverName"] == "fixture"
                assert params["environmentId"] is None and params["mode"] == mode
                assert any("waitingOnApproval" in f["params"]["status"].get("activeFlags", [])
                           for f in e.frames if f.get("method") == "thread/status/changed")
                e.send({"id":req["id"], "result":{"action":action, "content":content, "_meta":None}})
            e.complete()
            items=[f["params"]["item"] for f in e.frames
                   if f.get("params",{}).get("item",{}).get("type")=="mcpToolCall"]
            assert [i["status"] for i in items]==["inProgress","completed"]
            assert all(i["readOnlyHint"] is True and i["environmentId"] is None for i in items)
            assert items[0]["durationMs"] is None and items[1]["durationMs"]>=0
            data = json.loads(replies.read_text())
            assert receipt(api, "invoke")["output"][-1]["text"] == data["action"]
            if binary == BIN:
                assert CONTENT["label"] not in json.dumps([api.requests, e.frames])
                assert all(CONTENT["label"].encode() not in path.read_bytes()
                           for path in (api.codex / "sessions").rglob("*") if path.is_file())
            return params, data


class Elicitation(unittest.TestCase):
    def test_form_url_and_decline_match_release(self):
        for kwargs in [dict(content=CONTENT), dict(mode="url"), dict(action="decline"),
                       dict(action="cancel"), dict(never=True)]:
            with self.subTest(kwargs=kwargs):
                expected = capture(REFERENCE, **kwargs)
                self.assertEqual(capture(BIN, **kwargs), expected)

    def test_bad_values_and_noninteractive_calls_decline(self):
        for value in [dict(rank=1), dict(label="x"), {**CONTENT, "unknown":"x"}]:
            with self.subTest(value=value):
                self.assertEqual(capture(BIN, content=value)[1], {"action":"decline"})
        with Api(fixture) as api:
            replies = setup(api)
            api.run(BIN, "exec", "--json", "run")
            self.assertEqual(json.loads(replies.read_text()), {"action":"decline"})

    def test_interrupt_with_a_pending_form_ignores_late_answers(self):
        with Api(fixture) as api:
            replies = setup(api)
            with Editor(api) as e:
                e.initialize()
                tid = e.start(approvalPolicy="on-request")
                turn = e.turn(tid)
                req = e.wait(METHOD)
                e.call("turn/interrupt", threadId=tid, turnId=turn)
                e.complete(expected="interrupted")
                e.send({"id":req["id"], "result":{"action":"accept", "content":CONTENT, "_meta":None}})
                e.turn(tid)
                e.complete()
                self.assertTrue(any(f.get("method")=="serverRequest/resolved" and
                                    f["params"]["requestId"]==req["id"] for f in e.frames))
                if replies.exists():
                    self.assertNotIn(CONTENT["label"], replies.read_text())

    def test_terminal_validates_fields_and_requires_manual_confirmation(self):
        with Api(fixture) as api:
            replies = setup(api)
            with Tty(api, "-a", "on-request", "-m", "gpt-5.5") as ui:
                ui.expect("开始编程对话")
                ui.send("go\r")
                ui.expect("Confirm the label")
                ui.expect("必填")
                ui.send("a\r")
                ui.expect("格式或取值")
                ui.send(CONTENT["label"] + "\r")
                for field in ("locale", "pinned", "rank"):
                    ui.expect(field)
                    ui.send("/skip\r")
                ui.expect("输入 yes 发送确认")
                ui.send("\x1b[200~yes\x1b[201~")
                ui.expect("请手动输入答复")
                self.assertFalse(replies.exists())
                ui.send("yes\r")
                ui.expect("finished")
                ui.expect("默认模式")
                ui.exit()
            self.assertEqual(json.loads(replies.read_text()),
                             {"action":"accept","content":{"label":CONTENT["label"]}})
            self.assertNotIn(CONTENT["label"], json.dumps(api.requests))


if __name__ == "__main__":
    unittest.main(verbosity=2)
