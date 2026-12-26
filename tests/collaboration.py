"""End-to-end tests through Unix RPC, separate Node workers and local SSE.
No account, external API or dependency on the order of parallel requests.
"""
import json
import sqlite3
import subprocess
import threading
import unittest

import models
from sessions import BIN, Client, Project, RpcError, enable, plugin


def submit(c, line, kind="assistant"):
    if line.startswith("/"):
        name, _, args = line[1:].partition(" ")
        c.start(args, name)
    else:
        c.start(line)
    end = c.ended()
    assert end["kind"] == kind, (line, end)
    return end["text"]


def board(c, *commands):
    for command in commands:
        submit(c, "/team " + command)
    return c.view["team"]


def tasks(c):
    return [t["status"] for t in c.view["team"]["tasks"]]


def wire(req):
    return json.dumps(req, ensure_ascii=False)


class Local(unittest.TestCase):
    def setUp(self):
        self.p = Project()
        self.addCleanup(self.p.close)
        self.p.run()
        self.c = Client(self.p)

    def test_memory_controls_redaction_restart_and_isolation(self):
        c = self.c
        self.assertFalse(c.view["memory"]["enabled"])
        private = "版本号取自本地约定 蓝鹊"
        submit(c, "/remember " + private)
        self.assertIn(private, submit(c, "/memories"))
        observer = Client(self.p, observe=True)
        self.assertNotIn(private, wire(observer.view))
        self.assertNotIn(private, wire(c.call("session.history", before="")))
        self.assertIn("疑似", submit(c, "/remember api_key = fixture-value", "error"))
        self.assertNotIn(b"fixture-value", (self.p.state / "sessions.sqlite3").read_bytes())
        self.assertEqual(c.view["memory"]["saved"], 1)
        submit(c, "/memory on")
        submit(c, "我偏好用简体中文回答。")
        self.assertEqual(c.view["memory"]["pending"], 1)
        self.assertNotIn("简体中文", submit(c, "/memory recall 中文"))
        self.assertIn("简体中文", submit(c, "/memory pending"))
        submit(c, "/memory accept 2")
        self.p.stop()
        self.p.run()
        other = Client(self.p, session="next")
        self.assertIn("简体中文", submit(other, "/memory recall 中文"))
        self.assertIn("main", submit(other, "/memory show 1"))
        self.assertIn(private, submit(other, "/memory search 蓝鹊"))
        submit(other, "/memory edit 1 版本号以发布说明为准")
        self.assertNotIn(private, submit(other, "/memory"))
        submit(other, "/forget 2")
        submit(other, "/memory learn auto")
        submit(other, "我偏好用简体中文回答。")
        self.assertEqual(other.view["memory"]["saved"], 1)
        submit(other, "我偏好对测试结果逐项说明。")
        self.assertEqual(other.view["memory"]["saved"], 2)
        submit(other, "/memory chat read")
        submit(other, "我偏好输出额外日志。")
        self.assertEqual(other.view["memory"]["saved"], 2)
        submit(other, "/memory clear", "error")
        self.assertEqual(other.view["memory"]["saved"], 2)
        p2 = self.p.root / "other"
        p2.mkdir()
        separate = other.call("session.attach", version=1, root=str(p2), session="main", client="test", observe=False)
        self.assertEqual(separate["memory"]["saved"], 0)
        main = Client(self.p)
        submit(main, "/memory clear --confirm")
        self.assertEqual(main.view["memory"]["saved"], 0)
        with sqlite3.connect(self.p.state / "sessions.sqlite3") as db:
            self.assertEqual(db.execute("SELECT count(*) FROM memories").fetchone()[0], 0)
            self.assertFalse(db.execute("SELECT body FROM events WHERE body LIKE '%蓝鹊%'").fetchall())

    def test_upgrade_version_one_preserves_history_and_plan(self):
        c = self.c
        submit(c, "/inspect")
        c.control("set_plan", base="0", text="旧版已核对的计划")
        self.p.stop()
        file = self.p.state / "sessions.sqlite3"
        with sqlite3.connect(file) as db:
            for name in ["teams", "memory_policy", "memory_chat", "memories", "forgotten"]:
                db.execute("DROP TABLE " + name)
            old = json.loads(db.execute("SELECT config FROM sessions").fetchone()[0])
            old["catalog"].pop("services")
            for name in ["memory", "team"]:
                old["catalog"]["plugins"].remove(name)
            old["catalog"]["actions"] = [a for a in old["catalog"]["actions"] if
                                          a["id"] not in ("memory", "memories", "forget", "remember", "team")]
            db.execute("UPDATE sessions SET config=?", [json.dumps(old)])
            db.execute("PRAGMA user_version=1")
        self.p.run()
        c = Client(self.p)
        self.assertIn("parser.py", wire(c.view["events"]))
        self.assertEqual(c.view["plan"]["text"], "旧版已核对的计划")
        self.assertEqual(c.view["memory"]["learn"], "off")
        self.assertIn("team", c.view["catalog"]["services"])
        submit(c, "/memory on")
        submit(c, "/remember 老项目中的第一条记忆")
        with sqlite3.connect(file) as db:
            self.assertEqual(db.execute("PRAGMA user_version").fetchone()[0], 2)
            self.assertFalse(db.execute("PRAGMA foreign_key_check").fetchall())

    def test_service_replacement_cannot_acquire_new_authority(self):
        c = self.c
        submit(c, "/remember 本地自定义记录")
        code = """
        export default {id:"custom",provides:["memory"],activate(ctx) {
          const run = async t => "custom count " + (await t.manageMemory()).status.saved;
          ctx.provide("memory",run);
          ctx.action({id:"memory",title:"Count",description:"custom",run});
        }}
        """
        with self.assertRaises(RpcError):
            enable(c, self.p.package(code, plugin_id="custom", provides=("memory",), capabilities=("read",)))
        enable(c, self.p.package(code, plugin_id="custom", provides=("memory",), capabilities=("memory",)))
        self.assertNotIn("memory", c.view["catalog"]["plugins"])
        self.assertIn("memory", c.view["catalog"]["services"])
        self.assertEqual(submit(c, "/memory"), "custom count 1")
        c.control("disable", package="custom")
        c.snapshot()
        self.assertIn("本地自定义记录", submit(c, "/memory list"))

    def test_disabled_plugins_and_intersection(self):
        c = self.c
        submit(c, "/memory on")
        for name in ("memory", "team"):
            c.control("disable", package="builtin:" + name)
            v = c.snapshot()
            self.assertIsNone(v[name])
            self.assertNotIn(name, [a["id"] for a in v["catalog"]["actions"]])
            with self.assertRaises(RpcError):
                c.start("on", name)
        submit(c, "我偏好仅在授权后记录内容。")
        c.control("disable", package=None)
        self.assertEqual(c.snapshot()["memory"]["pending"], 0)
        enable(c, self.p.package(plugin("return 'ok'"), capabilities=("read",)))
        self.assertIn("memory", submit(c, "/remember 扩展未声明这项权限", "error"))
        self.assertIn("team", submit(c, "/team new 不可创建", "error"))
        self.assertIsNone(c.view["team"])

    def test_local_board_dependencies_failure_retry_and_cleanup(self):
        c = self.c
        b = board(c, "new 离线核对", "add tests --plan 阅读测试", "add docs 查看结构",
                  "task tests /read missing", "task docs /inspect", "task * --after=1,2 /search records")
        self.assertEqual(tasks(c), ["pending", "pending", "blocked"])
        self.assertEqual(b["tasks"][-1]["after"], [1, 2])
        submit(c, "/team task docs --after=4 /inspect", "error")
        submit(c, "/team task docs /team run", "error")
        submit(c, "/team add tests duplicate", "error")
        board(c, "run")
        self.assertEqual(tasks(c), ["failed", "done", "blocked"])
        self.assertIn("parser.py", submit(c, "/team show 2"))
        (self.p.ws / "missing").write_text("now exists")
        board(c, "retry 1", "claim 3 tests", "msg all 请留意测试", "run")
        self.assertEqual(tasks(c), ["done"] * 3)
        self.assertEqual([t["attempt"] for t in c.view["team"]["tasks"]], [2, 1, 1])
        other = Client(self.p, session="different")
        self.assertIsNone(other.view["team"])
        self.p.stop()
        self.p.run()
        c = Client(self.p)
        self.assertEqual(tasks(c), ["done"] * 3)
        self.assertIn("请留意测试", submit(c, "/team messages"))
        submit(c, "/team close", "error")
        board(c, "close --confirm")
        self.assertIsNone(c.view["team"])

    def test_team_serial_approvals_handoff_and_cancel_one(self):
        c = self.c
        c.control("mode", mode="code")
        b = board(c, "new 逐项审批", "add a 核对", "add b 修改",
                  "task a /run printf A > alpha", "task b /run printf B > beta")
        turn = c.start("run", "team")
        first = c.pending()
        self.assertTrue(first["title"].startswith("["))
        c.wait(lambda v: all(t["status"] == "running" for t in v["team"]["tasks"]))
        peer = Client(self.p, kind="gui")
        with self.assertRaises(RpcError):
            peer.control("team_signal", turn=turn, team=b["id"], signal={"kind": "stop", "name": "a"})
        peer.takeover()
        with self.assertRaises(RpcError):
            peer.control("decide", ticket=first["ticket"], allow=True)
        first_number = 1 if "[a " in first["title"] else 2
        peer.control("team_signal", turn=turn, team=b["id"], signal={"kind": "cancel", "number": first_number})
        peer.wait(lambda v: v["pending"] and v["pending"]["operation"] != first["operation"])
        peer.decide()
        peer.ended()
        self.assertEqual(tasks(peer).count("cancelled"), 1)
        self.assertEqual(tasks(peer).count("done"), 1)
        self.assertEqual((self.p.ws / "alpha").exists(), first_number == 2)
        self.assertEqual((self.p.ws / "beta").exists(), first_number == 1)
        with self.assertRaises(RpcError):
            peer.control("team_signal", turn=turn, team=b["id"], signal={"kind": "cancel", "number": first_number})

    def test_restart_never_replays_claim_or_command(self):
        c = self.c
        c.control("mode", mode="code")
        board(c, "new 失败恢复", "add a 修改", "task a /run touch should-not-exist",
              "task * --after=1 /inspect")
        c.start("run", "team")
        c.pending()
        self.p.stop(kill=True)
        self.p.run()
        c = Client(self.p)
        self.assertEqual(tasks(c), ["interrupted", "blocked"])
        self.assertIsNone(c.view["turn"])
        self.assertIsNone(c.view["pending"])
        board(c, "run")
        self.assertEqual(tasks(c), ["interrupted", "blocked"])
        self.assertFalse((self.p.ws / "should-not-exist").exists())

    def test_cancel_whole_team_during_approval(self):
        c = self.c
        c.control("mode", mode="code")
        board(c, "new 取消", "add a A", "add b B", "task a /run touch alpha", "task b /run touch beta")
        turn = c.start("run", "team")
        c.pending()
        c.control("cancel", turn=turn)
        self.assertEqual(c.ended()["kind"], "cancelled")
        self.assertEqual(tasks(c), ["cancelled", "cancelled"])
        self.assertIsNone(c.view["pending"])
        for name in ("alpha", "beta"):
            self.assertFalse((self.p.ws / name).exists())
        self.assertIn("parser.py", submit(c, "/inspect"))

    def test_cli_read_board_and_noninteractive_deny(self):
        c = self.c
        c.control("mode", mode="code")
        board(c, "new 本机", "add local command", "task local /run touch denied")
        args = [BIN / "cordiact", "-C", self.p.ws]
        result = subprocess.check_output([*args, "team", "--json"], env=self.p.env)
        self.assertEqual(json.loads(result)["goal"], "本机")
        c.close()
        result = subprocess.run([*args, "ask", "/team run"], env=self.p.env, capture_output=True, timeout=20)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("非交互模式", result.stderr.decode())
        self.assertFalse((self.p.ws / "denied").exists())


class Online(unittest.TestCase):
    setUp = models.Models.setUp

    def test_use_and_learn_are_independent_and_route_scoped(self):
        self.reply = lambda req, n: models.text("收到")
        c = self.c
        submit(c, "/remember 当前项目在清风机房执行复验")
        submit(c, "第一次")
        self.assertNotIn("清风机房", wire(self.requests[-1]))
        submit(c, "/memory use on")
        submit(c, "我偏好保留注释。")
        self.assertIn("清风机房", wire(self.requests[-1]))
        self.assertNotIn("清风机房", wire(self.requests[-1][2]["messages"][0]))
        self.assertNotIn("suggest_memory", wire(self.requests[-1]))
        self.assertEqual(c.view["memory"]["pending"], 0)
        c.control("model", provider="offline", model="")
        self.assertEqual(c.snapshot()["memory"]["saved"], 0)
        submit(c, "/memory on")
        submit(c, "/remember 仅供本地查看的记录")
        d = Client(self.p, session="online")
        d.control("model", provider="api", model="other")
        submit(d, "继续")
        self.assertIn("清风机房", wire(self.requests[-1]))
        self.assertNotIn("仅供本地", wire(self.requests[-1]))
        self.assertNotIn("第一次", wire(self.requests[-1]))
        submit(d, "/memory chat off")
        submit(d, "再来一次")
        self.assertNotIn("清风机房", wire(self.requests[-1]))
        submit(d, "/memory chat default")
        submit(d, "/forget 1")
        submit(d, "继续")
        self.assertNotIn("清风机房", wire(self.requests[-1]))
        self.assertEqual(len(self.requests), 5)

    def test_review_and_mcp_exclusion_and_failure(self):
        c = self.c
        submit(c, "/memory on")
        submit(c, "/memory learn auto")
        self.reply = lambda req, n: models.tool("m", "suggest_memory", text="项目约定使用蓝色标签") if n == 1 else models.text("已反馈")
        submit(c, "我偏好先做小范围测试。")
        self.assertEqual(c.view["memory"]["pending"], 1)
        self.assertEqual(c.view["memory"]["saved"], 1)
        self.assertIn("蓝色标签", submit(c, "/memory pending"))
        submit(c, "解释蓝色标签的规则")
        self.assertNotIn("项目约定使用蓝色标签", wire(self.requests[-1]))
        self.assertIn("先做小范围测试", wire(self.requests[-1]))
        self.reply = lambda *_: 401
        submit(c, "我偏好失败时不落库。", "error")
        self.assertEqual(c.view["memory"]["saved"], 1)
        c.control("mode", mode="code")
        import sys
        from pathlib import Path
        c.control("mcp", program=sys.executable, args=[str(Path(__file__).with_name("stdio_server.py"))], trust=True)
        name = c.snapshot()["mcp"][0].split()[0]
        self.reply = lambda req, n: models.tool("external", name, value="hello") if req["messages"][-1]["role"] != "tool" else models.text("done")
        c.start("我偏好工具辅助会话不参与学习。")
        c.pending()
        c.decide()
        self.assertEqual(c.ended()["text"], "done")
        self.assertEqual(c.view["memory"]["saved"], 1)

    def test_auto_lead_overlap_unblock_synthesis_and_private_history(self):
        c = self.c
        self.reply = lambda *_: models.text("private-parent-answer")
        submit(c, "private-parent-history")
        started = threading.Barrier(2, timeout=6)
        visits = []
        errors = []

        def reply(req, _):
            names = [t["function"]["name"] for t in req.get("tools", [])]
            data = wire(req)
            if "team_plan" in names:
                return models.tool("plan", "team_plan",
                                   members=[dict(name="a", role="reader", plan=True), dict(name="b", role="tests", plan=False)],
                                   tasks=[dict(owner="a", text="examine A", after=[]), dict(owner="b", text="examine B", after=[]),
                                          dict(owner="a", text="combine", after=[1, 2])])
            if not names:
                visits.append("summary")
                return models.text("总览 #1 #2 #3")
            name = req["messages"][-1]["content"]
            visits.append(name)
            if "private-parent" in data or "team_send" not in names:
                errors.append("worker authority or context")
            if name in ("examine A", "examine B"):
                try:
                    started.wait()
                except threading.BrokenBarrierError:
                    errors.append("model calls did not overlap")
                if ("create_file" in names) != (name == "examine B"):
                    errors.append("role mode")
                return models.text("result " + name)
            if name != "combine" or "result examine A" not in data or "result examine B" not in data:
                errors.append("missing dependencies")
            return models.text("combined evidence")

        self.reply = reply
        c.control("mode", mode="code")
        answer = submit(c, "/team auto review both paths")
        self.assertIn("总览", answer)
        self.assertEqual(tasks(c), ["done"] * 3)
        self.assertFalse(errors)
        self.assertEqual(set(visits[:2]), {"examine A", "examine B"})
        self.assertEqual(visits[2:], ["combine", "summary"])
        self.assertIn("combined evidence", wire(self.requests[-1]))
        self.assertEqual(len(self.requests), 6)
        self.reply = lambda *_: models.text("ok")
        submit(c, "继续")
        self.assertNotIn("combined evidence", wire(self.requests[-1]))
        self.assertNotIn("总览", wire(self.requests[-1]))
        self.assertIn("private-parent-answer", wire(self.requests[-1]))

    def test_messages_while_running_stop_and_resume(self):
        c = self.c
        b = board(c, "new direct coordination", "add a A", "add b B", "task a investigate-a", "task b investigate-b")
        gates = [threading.Event(), threading.Event()]
        release = threading.Event()
        self.addCleanup(release.set)

        def reply(req, _):
            raw = wire(req)
            if "investigate-b" in raw:
                gates[1].set()
                release.wait(8)
                return models.text("B reply")
            if "team_send" not in [m.get("name") for m in req["messages"]] and '"role": "tool"' not in raw:
                return models.tool("talk", "team_send", to="b", text="A finding")
            gates[0].set()
            release.wait(8)
            return models.text("A reply")

        self.reply = reply
        turn = c.start("run", "team")
        for g in gates:
            self.assertTrue(g.wait(6))
        c.control("team_signal", turn=turn, team=b["id"], signal=dict(kind="msg", to="b", text="new direction"))
        c.control("team_signal", turn=turn, team=b["id"], signal=dict(kind="stop", name="b"))
        release.set()
        c.ended()
        self.assertEqual(tasks(c), ["done", "cancelled"])
        self.assertEqual([m["from"] for m in c.view["team"]["messages"]], ["a", "user"])
        board(c, "start b", "retry 2")
        self.reply = lambda *_: models.text("new B reply")
        board(c, "run")
        self.assertEqual(tasks(c), ["done", "done"])
        incoming = wire(self.requests[-1])
        self.assertIn("new direction", incoming)
        self.assertIn("A finding", incoming)
        self.assertNotIn("A reply", incoming)
        self.assertNotIn("investigate-a", incoming)

    def test_same_tool_ids_independent_receipts_and_checkpoints(self):
        c = self.c
        c.control("mode", mode="code")
        board(c, "new 编写两个文件", "add a A", "add b B", "task a item-a", "task b item-b")

        def reply(req, _):
            if req["messages"][-1]["role"] == "tool":
                return models.text("saved")
            path = req["messages"][-1]["content"]
            return models.tool("same-id", "create_file", path=path, text="payload-" + path)

        self.reply = reply
        c.start("run", "team")
        operations = set()
        for _ in range(2):
            approval = c.pending()
            operations.add(approval["operation"])
            self.assertRegex(approval["title"], r"^\[[ab] · #[12]\]")
            c.decide()
        c.ended()
        self.assertEqual(len(operations), 2)
        self.assertEqual(tasks(c), ["done", "done"])
        for name in ("item-a", "item-b"):
            self.assertEqual((self.p.ws / name).read_text(), "payload-" + name)
            self.assertIn(name, submit(c, "/changes"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
