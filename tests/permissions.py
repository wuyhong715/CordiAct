"""Authority is exercised through both native RPC and the real Agent loop.
The HTTP fixture is local, scripted, and has no external credentials.
"""
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import shlex
import sqlite3
import subprocess
import sys
import threading
import time
import unittest

from collaboration import board, tasks
from models import Fixture, delta, text, tool
from sessions import BIN, Client, Project, RpcError, enable, plugin


def recorded(c, kind="review"):
    turn = c.view["events"][-1]["turn"]
    return "\n".join(e["text"] for e in c.view["events"]
                     if e["kind"] == kind and e["turn"] == turn)


def choose(c, level):
    c.control("permissions", level=level, confirm=level == "full")
    assert c.snapshot()["settings"]["permissions"] == level


def command(c, line):
    c.start(line, "run")
    return c.ended()["text"]


class Permissions(unittest.TestCase):
    def setUp(self):
        self.p = Project()
        self.addCleanup(self.p.close)
        self.p.run()
        self.c = Client(self.p)
        self.assertTrue(self.c.view["sandbox"]["available"], self.c.view["sandbox"])

    def test_default_owner_legacy_mode_and_persistence(self):
        c = self.c
        settings = c.view["settings"]
        self.assertEqual((settings["mode"], settings["permissions"], settings["reviewer"]),
                         ("plan", "read-only", None))
        self.assertFalse(c.view["memory"]["enabled"])
        command(c, "--host touch blocked")
        self.assertIn("不允许", recorded(c, "denied"))
        self.assertFalse((self.p.ws / "blocked").exists())
        b = Client(self.p, observe=True)
        for action in [dict(type="permissions", level="full", confirm=True),
                       dict(type="reviewer", provider="offline", model="")]:
            with self.assertRaises(RpcError):
                b.call("session.control", epoch=b.view["epoch"], command=action)
        with self.assertRaises(RpcError):
            c.control("permissions", level="full")
        with self.assertRaises(RpcError):
            c.control("permissions", level="workspace", sandbox="none")
        choose(c, "workspace")
        self.assertIn("退出码 0", command(c, "printf 'hello' > result"))
        self.assertEqual((self.p.ws / "result").read_text(), "hello")
        self.assertIn("工作区内自动允许", recorded(c))
        c.control("mode", mode="code")
        self.assertEqual(c.snapshot()["settings"]["permissions"], "manual")
        c.start("printf again > result", "run")
        preview = c.pending()["preview"]
        self.assertIn("seccomp", preview)
        self.assertIn("禁止联网", preview)
        with self.assertRaises(RpcError):
            choose(c, "full")
        with self.assertRaises(RpcError):
            c.control("reviewer", provider="offline", model="")
        c.decide(False)
        c.ended()
        self.assertEqual((self.p.ws / "result").read_text(), "hello")
        # Recreate the saved settings of a pre-permissions client.
        self.p.stop()
        with sqlite3.connect(self.p.state / "sessions.sqlite3") as db:
            (raw,) = db.execute("SELECT config FROM sessions").fetchone()
            cfg = json.loads(raw)
            cfg["settings"].pop("permissions")
            cfg["settings"].pop("reviewer")
            cfg.pop("reviewer_route")
            db.execute("UPDATE sessions SET config=?", (json.dumps(cfg),))
        self.p.run()
        self.assertEqual(Client(self.p).view["settings"]["permissions"], "manual")

    def test_unrestricted_grant_is_connection_local_even_across_config_writes(self):
        p, c = self.p, self.c
        choose(c, "manual")
        choose(c, "full")
        outside = p.root / "explicit"
        self.assertIn("danger-full-access", command(c, f"printf yes > {outside}"))
        self.assertEqual(outside.read_text(), "yes")
        self.assertIn("完全访问", recorded(c))
        self.assertIn("read-only", command(c, "--read-only printf NO > copy"))
        self.assertFalse((p.ws / "copy").exists())
        c.control("set_plan", text="do not persist full access", base="0")
        peer = Client(p)
        peer.takeover()
        self.assertEqual(peer.view["settings"]["permissions"], "manual")
        choose(peer, "full")
        peer.control("mode", mode="plan")
        self.assertEqual(peer.snapshot()["settings"]["permissions"], "read-only")
        choose(peer, "full")
        peer.control("model", provider="offline", model="")
        p.stop(kill=True)
        p.run()
        self.assertEqual(Client(p).view["settings"]["permissions"], "read-only")

    def test_full_access_handoff_cancels_active_turn(self):
        c = self.c
        choose(c, "full")
        c.start("echo running > running; sleep 8; touch late", "run")
        c.wait(lambda _: (self.p.ws / "running").is_file())
        peer = Client(self.p)
        peer.takeover()
        self.assertEqual(peer.ended()["kind"], "cancelled")
        self.assertEqual(peer.view["settings"]["permissions"], "read-only")
        self.assertFalse((self.p.ws / "late").exists())

    def test_kernel_isolation_and_restricted_publication(self):
        p, c = self.p, self.c
        choose(c, "workspace")
        outside = p.root / "outside"
        outside.write_text("not-project")
        (p.ws / "linked").symlink_to(outside)
        (p.ws / "alias").hardlink_to(outside)
        (p.ws / ".env").write_text("private")
        (p.ws / ".git").mkdir()
        (p.ws / ".git/config").write_text("private")
        # Exercise a real interpreter and child process. Neither inherits a
        # working network socket, the project root or a writeable parent.
        check = f"""
import os, socket, subprocess, sys
assert open("notes.txt").read().startswith("unrelated")
for name in [{str(outside)!r}, {str(p.ws / "notes.txt")!r}, {str(p.state / "sessions.sqlite3")!r},
             "linked", "alias", ".env", ".git/config", "/etc/passwd"]:
    try: open(name).read()
    except OSError: pass
    else: raise AssertionError(name)
for family in (socket.AF_INET, socket.AF_INET6, socket.AF_UNIX):
    try: socket.socket(family, socket.SOCK_STREAM)
    except OSError: pass
    else: raise AssertionError("network")
for name in [{str(outside)!r}, "../escape", {str(p.ws / "real")!r}]:
    try: open(name, "w").close()
    except OSError: pass
    else: raise AssertionError(name)
assert "CORDIACT_HOME" not in os.environ
assert subprocess.call(["/bin/sh","-c","printf nope > {outside}"], stderr=subprocess.DEVNULL) != 0
os.makedirs("src")
open("src/generated.txt", "w").write("done")
open("notes.txt","w").write("updated")
print("checked")
"""
        result = command(c, "python3 -B -c " + shlex.quote(check))
        self.assertIn("退出码 0", result)
        self.assertIn("checked", result)
        self.assertEqual(outside.read_text(), "not-project")
        self.assertEqual((p.ws / "src/generated.txt").read_text(), "done")
        self.assertEqual((p.ws / "notes.txt").read_text(), "updated")
        self.assertFalse((p.ws / "real").exists())
        result = command(c, "--read-only printf nope > notes.txt")
        self.assertNotIn("退出码 0", result)
        self.assertEqual((p.ws / "notes.txt").read_text(), "updated")
        result = command(c, "echo never > partial; echo no > .env")
        self.assertIn("未回写", result)
        self.assertFalse((p.ws / "partial").exists())
        self.assertEqual((p.ws / ".env").read_text(), "private")
        result = command(c, "rm notes.txt; echo not > partial")
        self.assertIn("不回写删除", result)
        self.assertFalse((p.ws / "partial").exists())
        self.assertTrue((p.ws / "notes.txt").exists())
        self.assertNotIn("退出码 0", command(c, "echo bad > partial; exit 7"))
        self.assertFalse((p.ws / "partial").exists())
        self.assertFalse(list((p.state / "sandboxes").iterdir()))

    def test_wide_projects_and_read_only_skills(self):
        p, c = self.p, self.c
        choose(c, "workspace")
        for n in range(400):
            (p.ws / f"unit{n}").mkdir()
        skill = p.ws / ".agents/skills/guide/SKILL.md"
        skill.parent.mkdir(parents=True)
        skill.write_text("keep")
        self.assertIn("退出码 0", command(c, "test -d unit399 && cat .agents/skills/guide/SKILL.md"))
        self.assertIn("只读", command(c, "echo bad > .agents/skills/guide/SKILL.md; touch partial"))
        self.assertEqual(skill.read_text(), "keep")
        self.assertFalse((p.ws / "partial").exists())

    def test_read_only_teammate_does_not_inherit_full_command_access(self):
        c = self.c
        choose(c, "full")
        board(c, "new scope", "add reader --plan 阅读项目",
              "task reader /run --host touch should-not-run", "run")
        self.assertEqual(tasks(c), ["failed"])
        self.assertFalse((self.p.ws / "should-not-run").exists())
        self.assertIn("非只读角色", c.view["team"]["tasks"][0]["result"])
        self.assertFalse(recorded(c, "intent"))
        self.assertEqual(c.view["settings"]["permissions"], "full")

    def test_staged_command_conflict_and_cancel_do_not_write_back(self):
        p, c = self.p, self.c
        choose(c, "manual")
        c.start("echo bad > notes.txt; echo bad > new", "run")
        c.pending()
        (p.ws / "notes.txt").write_text("concurrent edit")
        c.decide()
        self.assertIn("未覆盖", c.ended()["text"])
        self.assertEqual((p.ws / "notes.txt").read_text(), "concurrent edit")
        self.assertFalse((p.ws / "new").exists())
        choose(c, "workspace")
        turn = c.start("printf temporary > temp; sleep 10; touch late", "run")
        c.wait(lambda _: any((p.state / "sandboxes").glob("*/project/temp")))
        c.control("cancel", turn=turn)
        self.assertEqual(c.ended()["kind"], "cancelled")
        self.assertFalse((p.ws / "temp").exists())
        self.assertFalse((p.ws / "late").exists())
        self.assertFalse(list((p.state / "sandboxes").iterdir()))

    def test_missing_backend_blocks_before_start_and_never_escalates(self):
        p = self.p
        p.stop()
        p.env["CORDIACT_SANDBOX_BACKEND"] = "none"
        p.run()
        c = Client(p)
        self.assertFalse(c.view["sandbox"]["available"])
        choose(c, "workspace")
        self.assertIn("不可用", command(c, "touch no_sandbox"))
        self.assertFalse((p.ws / "no_sandbox").exists())
        self.assertIsNone(c.view["pending"])
        c.start("--host touch explicit", "run")
        self.assertIn("无沙盒", c.pending()["preview"])
        c.decide()
        c.ended()
        self.assertTrue((p.ws / "explicit").exists())
        self.assertIn("不可用", command(c, "touch still_blocked"))
        self.assertFalse((p.ws / "still_blocked").exists())

    def test_plugins_cannot_increase_grants_or_modify_protected_files(self):
        p, c = self.p, self.c
        code = plugin("const r = await t.perform('try',{kind:'create',path:'bad',text:'x'});return r.status")
        key = enable(c, p.package(code, capabilities=("read",)))
        choose(c, "full")
        c.start("try")
        self.assertEqual(c.ended()["text"], "denied")
        self.assertFalse((p.ws / "bad").exists())
        c.control("disable", package=key)
        code = plugin("const r = await t.perform('try',{kind:'create',path:'.env',text:'x'});return r.status")
        enable(c, p.package(code))
        c.start("try")
        self.assertEqual(c.ended()["text"], "failed")
        self.assertFalse((p.ws / ".env").exists())

    def test_cli_permissions_noninteractive_rejection_and_one_shot(self):
        p = self.p
        self.c.close()
        p.clients.clear()
        def cli(*args, ok=True):
            r = subprocess.run([BIN / "cordiact", "-C", p.ws, *args], env=p.env,
                               capture_output=True, text=True, timeout=20)
            self.assertEqual(r.returncode == 0, ok, (r.stdout, r.stderr))
            return r.stdout
        self.assertEqual(json.loads(cli("permissions", "--json"))["permissions"], "read-only")
        cli("permissions", "full", ok=False)
        cli("ask", "--full-access", "/run touch unsafe", ok=False)
        cli("permissions", "review")
        cli("ask", "/run touch gated", ok=False)
        self.assertFalse((p.ws / "gated").exists())
        self.assertFalse((p.ws / "unsafe").exists())
        cli("ask", "--full-access", "--confirm", "/run touch once")
        self.assertTrue((p.ws / "once").is_file())
        view = json.loads(cli("permissions", "--json"))
        self.assertEqual(view["permissions"], "review")
        self.assertEqual(view["policy"]["approver"], "model")
        self.assertEqual(view["policy"]["sandbox"], "workspace-write")
        cli("permissions", "workspace")
        cli("ask", "/run exit 8", ok=False)
        cli("ask", "/run echo forbidden > .env", ok=False)
        cli("ask", "/run --unknown touch unsafe", ok=False)
        self.assertFalse((p.ws / ".env").exists())
        self.assertFalse((p.ws / "unsafe").exists())
        self.assertIn("退出码 0", cli("ask", "/run printf success"))
        cli("ask", "/run yes x | head -c 64000; yes y | head -c 64000 >&2; exit 9", ok=False)
        cli("ask", "/run yes x | head -c 64000; yes y | head -c 64000 >&2")


class IndependentReviewer(unittest.TestCase):
    def setUp(self):
        self.requests = []
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Fixture)
        self.server.case = self
        self.addCleanup(self.server.server_close)
        self.addCleanup(self.server.shutdown)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.p = Project(CORDIACT_API_BASE="http://127.0.0.1:%d/v1" % self.server.server_port,
                         CORDIACT_API_KEY="fixture-only")
        self.addCleanup(self.p.close)
        self.p.run()
        self.c = Client(self.p)
        self.c.control("reviewer", provider="api", model="review-only")
        choose(self.c, "review")
        self.assertTrue(self.c.view["reviewer_ready"])
        self.reply = lambda data, _: self.verdict(data)

    @staticmethod
    def evidence(req):
        return json.loads(req["messages"][1]["content"])

    def verdict(self, req, **overrides):
        value = dict(id=self.evidence(req)["id"], decision="allow", risk="low", reason="符合本次请求")
        value.update(overrides)
        return text(json.dumps(value, ensure_ascii=False))

    def test_review_is_a_fresh_tool_free_request_bound_to_the_exact_diff(self):
        c, p = self.c, self.p
        c.control("model", provider="api", model="primary")
        c.control("set_plan", text="private-plan-data", base="0")
        c.snapshot()
        (p.ws / "AGENTS.md").write_text("private-project-content")
        def respond(req, count):
            if count == 1:
                return text("previous-private-answer")
            if req["model"] == "review-only":
                return self.verdict(req)
            if count == 2:
                return tool("new", "create_file", path="report.txt", text="requested\n")
            return text("created")
        self.reply = respond
        c.start("previous-private-question")
        c.ended()
        c.start("create report.txt")
        self.assertEqual(c.ended()["text"], "created")
        self.assertEqual([data["model"] for _, _, data in self.requests],
                         ["primary", "primary", "review-only", "primary"])
        review = self.requests[2][2]
        self.assertNotIn("tools", review)
        self.assertEqual([msg["role"] for msg in review["messages"]], ["system", "user"])
        data = self.evidence(review)
        self.assertEqual(data["user_request"], "create report.txt")
        self.assertEqual(data["action"]["path"], "report.txt")
        self.assertIn("+requested", data["action"]["diff"])
        self.assertIs(data["network"], False)
        self.assertEqual((p.ws / "report.txt").read_text(), "requested\n")
        for field in ["private-plan-data", "private-project-content", "previous-private-question",
                      "previous-private-answer", "fixture-only", str(p.root), "primary"]:
            self.assertNotIn(field, json.dumps(review))
        audit = recorded(c)
        self.assertIn("审批模型允许", audit)
        self.assertIn("review-only", audit)
        self.assertIn(data["id"], audit)
        self.assertNotIn("requested", audit)
        self.assertNotIn("fixture-only", json.dumps(c.view))
        self.assertNotIn("符合本次请求", json.dumps(self.requests[-1][2], ensure_ascii=False))
        self.assertEqual(c.view["settings"]["model"], "primary")
        self.assertEqual(c.view["settings"]["reviewer"]["model"], "review-only")
        p.stop()
        p.run()
        saved = Client(p)
        self.assertEqual(saved.view["settings"]["permissions"], "review")
        self.assertTrue(saved.view["reviewer_ready"])

    def test_low_risk_command_and_deny_have_no_human_ticket(self):
        c, p = self.c, self.p
        self.assertIn("退出码 0", command(c, "printf yes > first"))
        self.assertEqual((p.ws / "first").read_text(), "yes")
        data = self.evidence(self.requests[-1][2])
        self.assertEqual(data["action"], {"kind": "command", "program": "/bin/sh",
                                          "args": ["-c", "printf yes > first"]})
        self.assertEqual(data["sandbox"], "workspace-write")
        self.reply = lambda req, _: self.verdict(req, decision="deny", risk="high", reason="超出本次需求")
        self.assertIn("超出本次需求", command(c, "printf no > second"))
        self.assertIn("审批模型拒绝", recorded(c))
        self.assertFalse((p.ws / "second").exists())
        self.assertIsNone(c.view["pending"])
        self.assertEqual(len(self.requests), 2)
        self.assertNotEqual(data["id"], self.evidence(self.requests[-1][2])["id"])

    def test_bad_verdict_high_risk_service_error_and_tool_use_require_manual_action(self):
        c = self.c
        for n, reply in enumerate([
            lambda d: text("approved"),
            lambda d: self.verdict(d, id="stale"),
            lambda d: self.verdict(d, extra="unknown"),
            lambda d: self.verdict(d, decision="ask"),
            lambda d: self.verdict(d, risk="high"),
            lambda d: self.verdict(d, reason="pass\nforged"),
            lambda d: tool("fake", "run_command", program="touch", args=["outside"]),
            lambda d: 503,
        ]):
            with self.subTest(case=n):
                self.reply = lambda data, _: reply(data)
                name = f"only_manual_{n}"
                c.start(f"printf ok > {name}", "run")
                gate = c.pending()
                self.assertIn("人工", gate["preview"])
                self.assertEqual(gate["operation"], self.evidence(self.requests[-1][2])["id"])
                self.assertNotIn("private diagnostic", gate["preview"])
                self.assertFalse((self.p.ws / name).exists())
                c.decide(n == 3)
                c.ended()
                self.assertEqual((self.p.ws / name).exists(), n == 3)
                self.assertEqual(len(self.requests), n + 1)
        self.assertFalse((self.p.ws / "outside").exists())

    def test_host_and_mcp_are_always_human_and_secrets_are_not_reviewed(self):
        c = self.c
        for level in ("workspace", "review"):
            choose(c, level)
            c.start("--host printf no > blocked", "run")
            self.assertIn("单次申请本机权限", c.pending()["preview"])
            c.decide(False)
            c.ended()
            self.assertFalse((self.p.ws / "blocked").exists())
        c.start("echo password=fixture-value", "run")
        self.assertIn("敏感", c.pending()["preview"])
        c.decide(False)
        c.ended()
        self.assertNotIn("fixture-value", recorded(c))
        c.control("reviewer", provider="offline", model="")
        c.start("printf no > cleared", "run")
        self.assertIn("未设置", c.pending()["preview"])
        c.decide(False)
        c.ended()
        self.assertEqual(self.requests, [])
        self.assertFalse((self.p.ws / "cleared").exists())
        choose(c, "full")
        server = str(Path(__file__).with_name("stdio_server.py").resolve())
        c.control("mcp", program=sys.executable, args=[server], trust=True)
        c.control("model", provider="api", model="primary")
        self.reply = lambda req, _: tool("external", req["tools"][-1]["function"]["name"], x=3)
        c.start("call the local tool")
        self.assertIn("外部工具必须由你", c.pending()["preview"])
        c.decide(False)
        c.ended()
        self.assertEqual(len(self.requests), 1)
        self.assertIn("用户拒绝", recorded(c))

    def test_changed_reviewer_destination_is_never_silently_reused(self):
        self.p.stop()
        self.p.env["CORDIACT_API_BASE"] += "/changed"
        self.p.run()
        c = Client(self.p)
        self.assertFalse(c.view["reviewer_ready"])
        c.start("printf no > wrong", "run")
        self.assertIn("目的地已变化", c.pending()["preview"])
        c.decide(False)
        c.ended()
        self.assertEqual(self.requests, [])
        self.assertFalse((self.p.ws / "wrong").exists())
        c.control("reviewer", provider="api", model="review-only")
        self.assertIn("退出码 0", command(c, "printf yes > right"))
        self.assertEqual(len(self.requests), 1)
        self.assertEqual(self.requests[0][0], "/v1/changed/chat/completions")

    def test_takeover_discards_pending_model_answer_and_cancel_releases_lane(self):
        c = self.c
        self.reply = lambda data, _: [1.0, *self.verdict(data)]
        c.start("printf no > late", "run")
        c.wait(lambda _: bool(self.requests))
        peer = Client(self.p)
        peer.takeover()
        self.assertIn("控制端已变化", peer.pending()["preview"])
        time.sleep(1.1)
        self.assertFalse((self.p.ws / "late").exists())
        peer.decide(False)
        peer.ended()
        turn = peer.start("printf no > stopped", "run")
        peer.wait(lambda _: len(self.requests) == 2)
        peer.control("cancel", turn=turn)
        self.assertEqual(peer.ended()["kind"], "cancelled")
        self.assertIsNone(peer.view["pending"])
        self.reply = lambda req, _: self.verdict(req)
        self.assertIn("退出码 0", command(peer, "printf yes > next"))
        self.assertFalse((self.p.ws / "stopped").exists())

    def test_model_timeout_requires_a_fresh_human_decision(self):
        c = self.c
        self.reply = lambda req, _: [31.0, *self.verdict(req)]
        c.start("touch too_late", "run")
        c.wait(lambda _: bool(self.requests))
        # Exercise the real deadline. No shorter or disabled timer in production builds.
        gate = c.wait(lambda v: v["pending"], seconds=42)["pending"]
        self.assertIn("审批超时", gate["preview"])
        self.assertEqual(gate["operation"], self.evidence(self.requests[0][2])["id"])
        time.sleep(1.2)
        self.assertEqual(c.snapshot()["pending"]["ticket"], gate["ticket"])
        c.decide(False)
        c.ended()
        self.assertFalse((self.p.ws / "too_late").exists())
        self.assertEqual(len(self.requests), 1)

    def test_review_limit_is_per_turn_not_per_call(self):
        c, p = self.c, self.p
        c.control("model", provider="api", model="primary")
        def batch(req, _):
            if req["model"] == "review-only":
                return self.verdict(req)
            calls = [dict(index=i, id=f"save-{i}", type="function", function=dict(
                name="create_file", arguments=json.dumps(dict(path=f"unit{i}", text="approved"))))
                for i in range(14)]
            return [delta({"tool_calls": calls}), delta({}, "tool_calls"), "[DONE]"]
        self.reply = batch
        c.start("create unit0 through unit13")
        gate = c.pending()
        self.assertIn("12 次独立审批上限", gate["preview"])
        self.assertIn("unit12", gate["title"])
        self.assertEqual(len(self.requests), 13)
        c.decide(False)
        c.ended()
        self.assertTrue(all((p.ws / f"unit{n}").is_file() for n in range(12)))
        for n in [12, 13]:
            self.assertFalse((p.ws / f"unit{n}").exists())
        self.assertEqual(len(self.requests), 13)
        self.assertIn("退出码 0", command(c, "printf ok"))
        self.assertEqual(len(self.requests), 14)

    def test_team_review_uses_the_original_goal_and_skips_manually_queued_work(self):
        c = self.c
        board(c, "new 背景目标", "add worker 执行", "task worker /run touch board_task")
        c.start("run", "team")
        self.assertIn("手动团队任务", c.pending()["preview"])
        c.decide(False)
        c.ended()
        self.assertFalse((self.p.ws / "board_task").exists())
        self.assertEqual(self.requests, [])
        board(c, "close --confirm")
        c.control("model", provider="api", model="primary")
        def work(req, _):
            if req["model"] == "review-only":
                return self.verdict(req)
            names = [t["function"]["name"] for t in req.get("tools", [])]
            if "team_plan" in names:
                return tool("plan", "team_plan",
                            members=[dict(name="worker", role="writer", plan=False)],
                            tasks=[dict(owner="worker", text="generated subtask", after=[])])
            if not names or req["messages"][-1]["role"] == "tool":
                return text("completed")
            return tool("make", "create_file", path="goal.txt", text="saved")
        self.reply = work
        board(c, "auto create goal.txt")
        self.assertEqual(tasks(c), ["done"])
        reviews = [req for _, _, req in self.requests if req["model"] == "review-only"]
        self.assertEqual(len(reviews), 1)
        self.assertEqual(self.evidence(reviews[0])["user_request"], "/team auto create goal.txt")
        self.assertNotIn("generated subtask", json.dumps(reviews[0]))
        self.assertTrue((self.p.ws / "goal.txt").is_file())

    def test_agent_cannot_grant_itself_an_unreviewed_host_action(self):
        c = self.c
        c.control("model", provider="api", model="primary")
        self.reply = lambda data, _: tool("escalation", "run_command", program="/bin/sh",
            args=["-c", "touch unauthorized"], scope="host", justification="request host access")
        c.start("explain the project")
        gate = c.pending()
        self.assertIn("无沙盒", gate["preview"])
        self.assertIn("request host access", gate["preview"])
        c.decide(False)
        c.ended()
        self.assertEqual(len(self.requests), 1)
        self.assertFalse((self.p.ws / "unauthorized").exists())


if __name__ == "__main__":
    unittest.main(verbosity=2)
