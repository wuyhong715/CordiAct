"""Local HTTP fixtures exercise the official loop without using real tokens."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import sys
import threading
import time
import unittest

from sessions import Client, Project, RpcError


def delta(value, reason=None):
    return {"choices": [{"index": 0, "delta": value, "finish_reason": reason}]}


def tool(key, name, **args):
    data = json.dumps(args, ensure_ascii=False)
    return [delta({"tool_calls": [{"index": 0, "type": "function", "id": key,
                                  "function": {"name": name, "arguments": data[:4]}}]}),
            delta({"tool_calls": [{"index": 0, "function": {"arguments": data[4:]}}]}),
            delta({}, "tool_calls"), "[DONE]"]


def text(msg):
    return [delta({"content": msg}), delta({}, "stop"), "[DONE]"]


class Fixture(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        context = self.server.case
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        context.requests.append((self.path, self.headers.get("Authorization"), data))
        reply = context.reply(data, len(context.requests))
        if isinstance(reply, int):
            self.send_response(reply)
            self.send_header("Location", "/unexpected")
            self.end_headers()
            self.wfile.write(b'{"detail":"private diagnostic must not be echoed"}')
            return
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.end_headers()
        try:
            for item in reply:
                if isinstance(item, float):
                    time.sleep(item)
                    continue
                encoded = item if isinstance(item, str) else json.dumps(item, ensure_ascii=False)
                chunk = ("data: " + encoded + "\r\n\r\n").encode()
                for i in range(0, len(chunk), 5):
                    self.wfile.write(chunk[i:i + 5])
                    self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass


def repair_reply(req, step):
    tests = ('from unittest import TestCase\nfrom parser import records\n'
             'class Empty(TestCase):\n    def test_empty(self):\n'
             '        self.assertEqual(records("a\\n\\nb"), ["a", "b"])\n')
    if step == 1:
        return tool("read", "read_file", path="parser.py", start_line=1, count=80)
    if step == 2:
        return tool("new", "create_file", path="test_empty.py", text=tests)
    if step in (3, 5):
        return tool(f"run-{step}", "run_command", program="python3", args=["-B", "-m", "unittest", "-v"])
    if step == 4:
        read = next(m for m in req["messages"] if m.get("tool_call_id") == "read")
        rev = json.loads(read["content"])["value"]["revision"]
        return tool("edit", "edit_file", path="parser.py", revision=rev,
                    old_text="return source.splitlines()",
                    new_text="return [line for line in source.splitlines() if line.strip()]")
    return text("复验通过。")


class Models(unittest.TestCase):
    def setUp(self):
        self.requests = []
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Fixture)
        self.server.case = self
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.p = Project(CORDIACT_API_BASE="http://127.0.0.1:%d/v1" % self.server.server_port,
                         CORDIACT_API_KEY="fixture-api-only")
        self.addCleanup(self.p.close)
        self.p.run()
        self.c = Client(self.p)
        self.c.control("model", provider="api", model="test-model")

    def test_official_loop_red_green(self):
        c = self.c
        self.reply = repair_reply
        c.control("mode", mode="code")
        c.start("修复空行")
        for expected in ("test_empty.py", "python3", "parser.py", "python3"):
            self.assertIn(expected, c.pending()["preview"])
            c.decide()
        self.assertEqual(c.ended()["text"], "复验通过。")
        self.assertEqual(len(self.requests), 6)
        for path, header, req in self.requests:
            self.assertEqual((path, header), ("/v1/chat/completions", "Bearer fixture-api-only"))
            self.assertEqual(req["model"], "test-model")
            self.assertTrue(req["stream"])
        receipts = [json.loads(m["content"]) for m in self.requests[-1][2]["messages"] if m["role"] == "tool"]
        self.assertEqual([r["value"]["exit_code"] for r in receipts if "exit_code" in r["value"]], [1, 0])
        self.assertEqual((self.p.ws / "notes.txt").read_text(), "unrelated changes\n")
        self.assertNotIn("fixture-api-only", json.dumps(c.snapshot()))
        self.assertNotIn(b"fixture-api-only", (self.p.state / "sessions.sqlite3").read_bytes())

    def test_stream_error_and_redirect_never_dispatch(self):
        self.c.control("mode", mode="code")
        partial = tool("write", "create_file", path="blocked", text="bad")
        for n, reply in enumerate((partial[:-1], [delta({"content": "文字"}), *partial[:-2],
                {"error": {"code": "subscription_sharing_usage_limit_exceeded"}}], 307, 401)):
            self.reply = lambda *_: reply
            self.c.start("try")
            last = self.c.ended()
            self.assertEqual(last["kind"], "error")
            self.assertNotIn("private diagnostic", last["text"])
            self.assertEqual(len(self.requests), n + 1)
            self.assertFalse((self.p.ws / "blocked").exists())
            self.assertIsNone(self.c.view["pending"])

    def test_plan_cancel_and_accounts(self):
        c = self.c
        self.reply = lambda *_: [delta({"content": "临时文字"}), 2.0, delta({}, "stop"), "[DONE]"]
        turn = c.start("只读计划")
        c.wait(lambda v: v["stream"] == "临时文字")
        names = [t["function"]["name"] for t in self.requests[-1][2]["tools"]]
        self.assertEqual(names, ["list_files", "read_file", "search"])
        c.control("cancel", turn=turn)
        self.assertEqual(c.ended()["kind"], "cancelled")
        with self.assertRaises(RpcError):
            c.control("model", provider="chatgpt", model="fake")
        self.assertEqual(c.snapshot()["settings"]["provider"], "api")
        self.assertEqual(len(self.requests), 1)

    def test_missing_executable_is_a_confirmed_failure(self):
        c = self.c
        c.control("mode", mode="code")
        self.reply = lambda _, n: tool("missing", "run_command", program="no-such-cordi-tool",
                                      args=[]) if n == 1 else text("tool unavailable")
        c.start("check local tool")
        self.assertIn("no-such-cordi-tool", c.pending()["preview"])
        c.decide()
        self.assertEqual(c.ended()["text"], "tool unavailable")
        receipt = json.loads(self.requests[-1][2]["messages"][-1]["content"])
        self.assertEqual(receipt["status"], "failed")
        self.assertIsNone(receipt["value"]["exit_code"])
        self.assertIn("未启动", receipt["value"]["reason"])
        self.assertNotIn("unknown", [event["kind"] for event in c.view["events"]])

    def test_local_mcp(self):
        c = self.c
        server = str(Path(__file__).with_name("stdio_server.py").resolve())
        c.control("mode", mode="code")
        with self.assertRaises(RpcError):
            c.control("mcp", program=sys.executable, args=[server], trust=False)
        c.control("mcp", program=sys.executable, args=[server], trust=True)
        self.assertEqual(c.snapshot()["mcp"], ["mcp_0 · count"])
        self.reply = lambda _, step: tool("call", "mcp_0", value="ab") if step == 1 else text("完成")
        c.start("count")
        self.assertIn("count", c.pending()["preview"])
        c.decide()
        self.assertEqual(c.ended()["text"], "完成")
        receipt = json.loads(self.requests[-1][2]["messages"][-1]["content"])
        self.assertEqual(receipt["value"]["content"], [{"type": "text", "text": "2"}])
        c.control("mcp_stop")
        self.assertEqual(c.snapshot()["mcp"], [])

    def test_plan_revisions_are_user_owned_and_following_is_explicit(self):
        c, gui = self.c, Client(self.p, "gui")
        c.control("set_plan", base="0", text="先添加测试，再修改 parser.py")
        with self.assertRaisesRegex(RpcError, "计划已更新"):
            c.start("old prompt")
        state = gui.snapshot()
        self.assertEqual(state["plan"], {"revision": "1", "text": "先添加测试，再修改 parser.py"})
        gui.takeover()
        with self.assertRaisesRegex(RpcError, "其他客户端"):
            gui.control("set_plan", base="0", text="stale revision")
        gui.control("set_plan", base="1", text="验证空行，保留用户改动")
        gui.snapshot()
        gui.start("", "outline")
        self.assertIn("第 2 版", gui.ended()["text"])
        self.assertEqual(self.requests, [])
        self.reply = lambda *_: text("只读检查完成")
        gui.start("先看项目约定", "follow-plan")
        self.assertEqual(gui.ended()["text"], "只读检查完成")
        req = self.requests[0][2]
        prompt = req["messages"][-1]["content"]
        self.assertIn("验证空行，保留用户改动", prompt)
        self.assertIn("先看项目约定", prompt)
        self.assertNotIn("edit_file", [tool["function"]["name"] for tool in req["tools"]])
        self.p.stop()
        self.p.run()
        c = Client(self.p)
        self.assertEqual(c.view["plan"]["revision"], "2")
        c.control("set_plan", base="2", text="")
        self.assertEqual(c.snapshot()["plan"], {"revision": "3", "text": ""})
        c.start("", "follow-plan")
        self.assertIn("请先", c.ended()["text"])
        self.assertEqual(len(self.requests), 1)

    def test_paged_directories_and_nested_project_instructions(self):
        c = self.c
        root = self.p.ws
        area = root / "lib"
        area.mkdir()
        for folder in (root, area):
            for number in range(204):
                (folder / f"00-{number:03}").touch()
        (root / "AGENTS.md").write_text("root project guidance")
        (area / "AGENTS.md").write_text("nested project guidance")
        (area / "sample.txt").write_text("one specific file")
        (root / "empty.txt").touch()
        (root / "long file.txt").write_text("test-line\n" * 500 + "last line")
        c.start("", "inspect")
        page = c.ended()["text"]
        self.assertIn("root project guidance", page)
        self.assertIn("/inspect --offset=200", page)
        self.assertNotIn("long file.txt", page)
        c.start("--offset=200", "inspect")
        self.assertIn("long file.txt", c.ended()["text"])
        c.start("empty.txt", "read")
        empty = c.ended()
        self.assertEqual(empty["kind"], "assistant")
        self.assertIn("文件为空", empty["text"])
        c.start("long file.txt", "read")
        self.assertIn("/read --line=501 long file.txt", c.ended()["text"])
        c.start("--line=501 long file.txt", "read")
        self.assertEqual(c.ended()["text"], "last line")
        c.start("test-line", "search")
        self.assertIn("结果不完整", c.ended()["text"])
        self.assertEqual(self.requests, [])
        self.reply = lambda _, n: tool("one", "read_file", path="lib/sample.txt",
                                      start_line=1, count=20) if n == 1 else text("done")
        c.start("read the example")
        self.assertEqual(c.ended()["text"], "done")
        self.assertEqual(len(self.requests), 2)
        first = self.requests[0][2]["messages"]
        self.assertIn("root project guidance", first[0]["content"])
        self.assertNotIn("nested project guidance", json.dumps(first))
        final = self.requests[-1][2]["messages"]
        result = json.loads(final[-1]["content"])["value"]
        self.assertEqual(result["project_instructions"], [
            {"path": "lib/AGENTS.md", "text": "nested project guidance", "truncated": False}
        ])

    def test_context_excludes_local_actions_failed_turns_and_other_destinations(self):
        c = self.c
        self.reply = lambda *_: text("answer on A")
        c.start("local only", "search")
        c.ended()
        (self.p.ws / "note.txt").write_text("private local body")
        c.start("note.txt", "read")
        self.assertIn("private local body", c.ended()["text"])
        c.start("prompt on A")
        self.assertEqual(c.ended()["text"], "answer on A")
        self.assertEqual([m["role"] for m in self.requests[-1][2]["messages"]], ["system", "user"])
        self.reply = lambda *_: 401
        c.start("failed on A")
        self.assertEqual(c.ended()["kind"], "error")
        self.reply = lambda *_: text("done")
        c.start("continue")
        c.ended()
        self.assertEqual([m["content"] for m in self.requests[-1][2]["messages"][1:]],
                         ["prompt on A", "answer on A", "continue"])
        # Same test server, different API base. Reconfigure deliberately.
        self.p.stop()
        self.p.env["CORDIACT_API_BASE"] += "/second"
        self.p.run()
        c = Client(self.p)
        c.control("model", provider="api", model="test-model")
        c.start("prompt on B")
        c.ended()
        self.assertEqual([m["content"] for m in self.requests[-1][2]["messages"][1:]], ["prompt on B"])
        self.assertIn("private local body", json.dumps(c.view["events"]))
        self.assertNotIn("private local body", json.dumps(self.requests))


if __name__ == "__main__":
    unittest.main(verbosity=2)
