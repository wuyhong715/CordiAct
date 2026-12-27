"""Isolated integration tests for both RPC boundaries. No account or network service."""
import io
import http.client
import gzip
import json
import os
from pathlib import Path
import shutil
import signal
import socket
import sqlite3
import subprocess
import tarfile
import tempfile
import time
import unittest
from urllib.parse import parse_qs, urlsplit
import uuid

ROOT = Path(__file__).resolve().parents[1]
BIN = Path(os.environ.get("CORDIACT_BIN", ROOT / "target/debug")).resolve()
PACKAGE = Path(os.environ.get(
    "CORDIACT_TEST_PLUGIN", ROOT / "artifacts/cordiact-example-test-first-0.1.0.tgz"
)).resolve()


class RpcError(Exception):
    pass


class Client:
    def __init__(self, project, kind="test", session="main", observe=False):
        self.sock = socket.socket(socket.AF_UNIX)
        self.sock.settimeout(15)
        self.sock.connect(str(project.socket))
        self.reader = self.sock.makefile("rb")
        project.clients.append(self)
        self.view = self.call("session.attach", version=2, root=str(project.ws),
                              session=session, client=kind, observe=observe)

    def close(self):
        self.reader.close()
        self.sock.close()

    def call(self, method, **params):
        key = uuid.uuid4().hex
        request = dict(jsonrpc="2.0", id=key, method=method, params=params)
        self.sock.sendall(json.dumps(request).encode() + b"\n")
        frame = json.loads(self.reader.readline(1024 * 1024))
        assert frame["id"] == key and frame["jsonrpc"] == "2.0"
        if "error" in frame:
            raise RpcError(frame["error"]["message"])
        return frame["result"]

    def control(self, kind, **kwargs):
        return self.call("session.control", epoch=self.view["epoch"],
                         command=dict(type=kind, **kwargs))

    def snapshot(self):
        self.view = self.call("session.snapshot", revision="")
        return self.view

    def wait(self, test, seconds=10):
        until = time.monotonic() + seconds
        while time.monotonic() < until:
            if test(self.snapshot()):
                return self.view
            time.sleep(.025)
        raise AssertionError((self.view["phase"], str(self.view["events"][-4:])[:1600]))

    def start(self, prompt, action=None, key=None):
        return self.control("submit", prompt=prompt, action=action,
                            plan_revision=self.view["plan"]["revision"],
                            key=key or uuid.uuid4().hex, generation=self.view["generation"])["turn"]

    def ended(self):
        return self.wait(lambda v: v["turn"] is None)["events"][-1]

    def pending(self):
        return self.wait(lambda v: v["pending"] is not None)["pending"]

    def decide(self, allow=True):
        return self.control("decide", ticket=self.view["pending"]["ticket"], allow=allow)

    def takeover(self):
        self.call("session.takeover", epoch=self.view["epoch"])
        assert self.snapshot()["owner"]


class Project:
    def __init__(self, **options):
        self.tmp = tempfile.TemporaryDirectory(prefix="ca-", dir="/tmp")
        self.root = Path(self.tmp.name)
        self.ws = self.root / "code"
        self.state = self.root / "private"
        self.socket = self.state / "runtime.sock"
        self.clients = []
        self.daemon = None
        self.env = {k: os.environ[k] for k in
                    ("HOME", "PATH", "DISPLAY", "LANG", "LD_LIBRARY_PATH",
                     "XDG_RUNTIME_DIR", "XAUTHORITY", "CORDIACT_DEV_DIST", "CORDIACT_NODE")
                    if k in os.environ}
        self.env.update(CORDIACT_HOME=str(self.state), **options)
        shutil.copytree(ROOT / "examples/blank-lines", self.ws)
        (self.ws / "notes.txt").write_text("unrelated changes\n")

    def run(self, *extra):
        self.daemon = subprocess.Popen([BIN / "cordiactd", *extra], env=self.env)
        for _ in range(200):
            if self.daemon.poll() is not None:
                raise RuntimeError("runtime did not start")
            if self.socket.exists():
                with socket.socket(socket.AF_UNIX) as probe:
                    if probe.connect_ex(str(self.socket)) == 0:
                        return
            time.sleep(.025)
        raise TimeoutError()

    def stop(self, kill=False):
        for client in self.clients:
            client.close()
        self.clients.clear()
        if self.daemon and self.daemon.poll() is None:
            if kill:
                self.daemon.kill()
            else:
                self.daemon.terminate()
            self.daemon.wait(timeout=10)

    def close(self):
        self.stop()
        self.tmp.cleanup()

    def package(self, code, *, version="1.0.0", scripts=False, extra=None,
                capabilities=("read", "command", "write"), api=1, plugin_id="external", provides=("loop",)):
        pkg = dict(name="local-cordi-test", type="module", version=version, cordiact="cordiact.json")
        if scripts:
            pkg["scripts"] = {"install": "exit 1"}
        manifest = dict(api=api, id=plugin_id, entry="plugin.mjs",
                        provides=list(provides), capabilities=list(capabilities))
        files = {"package.json": json.dumps(pkg), "LICENSE": "Apache-2.0",
                 "cordiact.json": json.dumps(manifest), "plugin.mjs": code}
        if extra:
            files.update(extra)
        path = self.root / ("example-" + uuid.uuid4().hex + ".tgz")
        with tarfile.open(path, "w:gz") as archive:
            for name, text in files.items():
                info = tarfile.TarInfo("package/" + name)
                data = text.encode()
                info.size = len(data)
                archive.addfile(info, io.BytesIO(data))
        return path


def install(client, path):
    p = client.control("install", source=str(path))["package"]
    return f'{p["id"]}@{p["version"]}-{p["digest"][:16]}'


def enable(client, path):
    key = install(client, path)
    client.control("enable", package=key, trust=True)
    client.snapshot()
    return key


def plugin(body):
    return ("export default {id:'external',provides:['loop'],activate(c){"
            "c.provide('loop',async t=>{" + body + "})}}")


class Sessions(unittest.TestCase):
    def setUp(self):
        self.p = Project()
        self.addCleanup(self.p.close)
        self.p.run()
        self.c = Client(self.p, "tui")

    def test_offline_plan_and_duplicate(self):
        c = self.c
        first = c.start("explain", key="unique")
        self.assertEqual(first, c.start("explain", key="unique"))
        with self.assertRaises(RpcError):
            c.start("different", key="unique")
        self.assertIn("未调用模型", c.ended()["text"])
        c.start("touch rejected", "run")
        c.ended()
        self.assertTrue(any(e["kind"] == "denied" for e in c.view["events"]))
        self.assertFalse((self.p.ws / "rejected").exists())
        self.assertIsNone(c.call("session.snapshot", revision=c.view["revision"]))
        self.p.stop()
        self.p.run()
        c = Client(self.p)
        self.assertEqual(first, c.start("explain", key="unique"))
        self.assertIsNone(c.snapshot()["turn"])

    def test_sdk_starter_adds_a_read_only_action_without_replacing_the_loop(self):
        tui = self.c
        gui = Client(self.p, "gui")
        (self.p.ws / "notes.md").write_text("one\ntwo\nTODO: add tests\nFIXME: parser\n")
        key = enable(tui, PACKAGE.with_name("cordiact-example-markers-0.1.0.tgz"))
        self.assertEqual(gui.snapshot()["catalog"], tui.view["catalog"])
        self.assertIn("coding", tui.view["catalog"]["plugins"])
        self.assertIn("markers", [a["id"] for a in gui.view["catalog"]["actions"]])
        tui.start("", "markers")
        self.assertIn("notes.md:3  TODO: add tests", tui.ended()["text"])
        gui.takeover()
        gui.start("FIXME", "markers")
        self.assertIn("notes.md:4  FIXME: parser", gui.ended()["text"])
        gui.control("mode", mode="code")
        gui.start("touch blocked", "run")
        gui.ended()
        self.assertTrue(any(e["kind"] == "denied" for e in gui.view["events"]))
        self.assertFalse((self.p.ws / "blocked").exists())
        gui.control("disable", package=key)
        self.assertNotIn("markers", [a["id"] for a in tui.snapshot()["catalog"]["actions"]])

    def test_replacement_loop_two_clients_and_persistence(self):
        a = self.c
        key = install(a, PACKAGE)
        self.assertNotIn("test-first", a.snapshot()["catalog"]["plugins"])
        with self.assertRaises(RpcError):
            a.control("enable", package=key, trust=False)
        a.control("enable", package=key, trust=True)
        b = Client(self.p, "gui")
        self.assertIn("test-first", a.snapshot()["catalog"]["plugins"])
        self.assertNotIn("coding", a.view["catalog"]["plugins"])
        self.assertEqual(a.view["catalog"], b.view["catalog"])
        self.assertFalse(b.view["owner"])
        a.start("repair")
        self.assertIn("回归测试", a.ended()["text"])
        self.assertFalse((self.p.ws / "test_blank.py").exists())
        a.control("mode", mode="code")
        turn = a.start("repair")
        self.assertIn("+class BlankLinesTest", a.pending()["preview"])
        a.decide()
        self.assertIn("python3", a.pending()["preview"])
        a.decide()
        old = a.pending()
        self.assertIn("+    return [line", old["preview"])
        self.assertEqual(b.pending()["ticket"], "")
        b.takeover()
        self.assertEqual(a.view["worker"], b.view["worker"])
        self.assertNotEqual(b.view["pending"]["ticket"], old["ticket"])
        with self.assertRaises(RpcError):
            a.decide()
        with self.assertRaises(RpcError):
            b.control("decide", ticket=old["ticket"], allow=True)
        b.decide()
        b.pending()
        b.decide()
        self.assertIn("均通过", b.ended()["text"])
        self.assertEqual(a.snapshot()["events"], b.view["events"])
        rows = [e for e in b.view["events"] if e["turn"] == turn]
        self.assertEqual(len([e for e in rows if "退出码 1" in e["text"]]), 1)
        self.assertEqual(len([e for e in rows if "退出码 0" in e["text"]]), 1)
        self.assertEqual((self.p.ws / "notes.txt").read_text(), "unrelated changes\n")
        self.p.stop()
        self.p.run()
        a = Client(self.p)
        self.assertEqual(a.view["events"], b.view["events"])
        self.assertIsNone(a.view["worker"])
        a.start("", "test-changes")
        a.pending()
        a.decide()
        self.assertEqual(a.ended()["text"], "测试通过。")
        a.control("disable", package=None)
        self.assertNotIn("test-first", a.snapshot()["catalog"]["plugins"])
        a.control("rollback", trust=True)
        self.assertIn("test-first", a.snapshot()["catalog"]["plugins"])

    def test_conflict_cancel_and_disconnect(self):
        a = self.c
        enable(a, PACKAGE)
        a.control("mode", mode="code")
        a.start("repair")
        a.pending()
        a.decide()
        a.pending()
        a.decide()
        old = a.pending()
        a.close()
        b = Client(self.p, "gui")
        if not b.view["owner"]:
            b.wait(lambda v: v["controller"] is None)
            b.takeover()
        self.assertNotEqual(b.pending()["ticket"], old["ticket"])
        path = self.p.ws / "parser.py"
        path.write_text("user edit\n")
        b.decide()
        b.ended()
        self.assertEqual(path.read_text(), "user edit\n")
        self.assertIn("conflict", [e["kind"] for e in b.view["events"]])
        b.start("echo blocked > rejected", "run")
        b.pending()
        b.decide(False)
        b.ended()
        self.assertFalse((self.p.ws / "rejected").exists())
        turn = b.start("--host touch started; sleep 20; touch escaped", "run")
        b.pending()
        b.decide()
        b.wait(lambda _: (self.p.ws / "started").exists())
        b.control("cancel", turn=turn)
        self.assertEqual(b.ended()["kind"], "cancelled")
        self.assertFalse((self.p.ws / "escaped").exists())

    def test_abort_worker_before_and_after_approval(self):
        a = self.c
        a.control("mode", mode="code")
        a.start("touch forbidden", "run")
        a.pending()
        os.kill(a.view["worker"], signal.SIGKILL)
        self.assertEqual(a.ended()["kind"], "error")
        self.assertIsNone(a.view["pending"])
        self.assertFalse((self.p.ws / "forbidden").exists())
        a.start("--host touch started; sleep 0.3; echo once >> runs", "run")
        a.pending()
        a.decide()
        a.wait(lambda _: (self.p.ws / "started").exists())
        os.kill(a.view["worker"], signal.SIGKILL)
        self.assertEqual(a.ended()["kind"], "error")
        self.assertTrue(any("退出码 0" in e["text"] for e in a.view["events"]))
        a.start("", "inspect")
        self.assertIn("runs", a.ended()["text"])
        self.assertEqual((self.p.ws / "runs").read_text(), "once\n")

    def test_unresponsive_loop_and_catalog_rollback(self):
        a = self.c
        old = a.view["generation"]
        enable(a, self.p.package(plugin("while(true){}")))
        with self.assertRaises(RpcError):
            a.control("submit", prompt="x", action="inspect", key="stale", generation=old)
        turn = a.start("blocked")
        a.wait(lambda v: v["phase"] == "处理中")
        a.control("cancel", turn=turn)
        self.assertEqual(a.ended()["kind"], "cancelled")
        a.control("disable", package=None)
        a.snapshot()
        broken = self.p.package("throw Error('activation failed')")
        with self.assertRaises(RpcError):
            enable(a, broken)
        a.start("", "inspect")
        self.assertIn("parser.py", a.ended()["text"])
        a.control("no_loop")
        self.assertFalse(a.snapshot()["catalog"]["loop"])
        with self.assertRaises(RpcError):
            a.start("new task")
        self.assertTrue(a.call("session.history", before=""))

    def test_archives_and_permissions(self):
        a = self.c
        for kw in [dict(api=2), dict(scripts=True), dict(extra={"../escaped": "x"})]:
            with self.assertRaises(RpcError):
                install(a, self.p.package("void 0", **kw))
        self.assertFalse((self.p.state / "escaped").exists())
        code = plugin("const r=await t.perform('c',{kind:'create',path:'x',text:'invalid'});return r.status")
        key = enable(a, self.p.package(code, capabilities=("read",)))
        a.control("mode", mode="code")
        a.start("try write")
        self.assertEqual(a.ended()["text"], "denied")
        self.assertFalse((self.p.ws / "x").exists())
        a.control("disable", package=None)
        next((self.p.state / "packages").glob("*.tgz")).write_bytes(b"invalid")
        with self.assertRaises(RpcError):
            a.control("enable", package=key, trust=True)

    def test_approved_commands_use_reviewed_development_directories_only(self):
        p = self.p
        p.stop()
        directory = p.root / "local tools"
        directory.mkdir()
        tool = directory / "sample-check"
        tool.write_text("#!/bin/sh\nprintf 'project helper %s\\n' \"$HOME\"\n"
                        "test -z \"$CORDIACT_API_KEY$OPENAI_API_KEY$CORDIACT_HOME$EXTRA_DATA\" || exit 42\n")
        tool.chmod(0o755)
        p.env.update(CORDIACT_TOOL_PATH=str(directory), CORDIACT_TOOL_HOME=str(p.root),
                     CORDIACT_API_KEY="dummy", OPENAI_API_KEY="dummy", EXTRA_DATA="dummy")
        p.run()
        c = Client(p)
        c.control("mode", mode="code")
        c.start("--host sample-check", "run")
        preview = c.pending()["preview"]
        self.assertIn("PATH  " + str(directory) + ":/usr/local/bin:/usr/bin:/bin", preview)
        self.assertIn("HOME  " + str(p.root), preview)
        self.assertNotIn("dummy", preview)
        c.decide()
        result = c.ended()["text"]
        self.assertIn("退出码 0", result)
        self.assertIn("project helper " + str(p.root), result)
        p.stop()
        p.env["CORDIACT_TOOL_PATH"] = "relative:/bin"
        p.run()
        c = Client(p)
        c.start("--host sample-check", "run")
        self.assertIn("绝对路径", c.ended()["text"])
        self.assertIsNone(c.view["pending"])

    def test_skill_metadata_is_separate_from_the_body(self):
        p = self.p.ws / ".agents/skills/explain"
        p.mkdir(parents=True)
        (p / "SKILL.md").write_text("---\nname: explain\ndescription: 解释代码\n---\n只有显式选择才读取正文\n")
        c = self.c
        c.start("", "skills")
        description = c.ended()["text"]
        self.assertIn("/skill explain", description)
        self.assertIn("解释代码", description)
        self.assertNotIn("正文", description)
        c.start("explain", "skill")
        self.assertIn("正文", c.ended()["text"])
        c.start("../escape", "skill")
        self.assertIn("用法", c.ended()["text"])

    def test_duplicate_operation_uses_original_receipt(self):
        code = plugin("const op={kind:'command',program:'/bin/sh',args:['-c','echo once >> log']};"
                      "const first=await t.perform('same',op);const second=await t.perform('same',op);"
                      "return first.id===second.id?'same':'duplicate'")
        c = self.c
        enable(c, self.p.package(code))
        c.control("mode", mode="code")
        c.start("submit")
        c.pending()
        c.decide()
        self.assertEqual(c.ended()["text"], "same")
        self.assertEqual((self.p.ws / "log").read_text(), "once\n")

    def test_crash_recovery_marks_unknown(self):
        a = self.c
        a.control("mode", mode="code")
        # This case must observe a live effect before the daemon crashes.
        a.start("--host echo once >> marker; sleep 0.5", "run")
        a.pending()
        a.decide()
        a.wait(lambda _: (self.p.ws / "marker").exists())
        self.p.stop(kill=True)
        self.p.run()
        b = Client(self.p)
        self.assertEqual(b.view["events"][-1]["kind"], "interrupted")
        self.assertEqual(b.view["events"][-2]["kind"], "unknown")
        self.assertIsNone(b.view["turn"])
        with sqlite3.connect(self.p.state / "sessions.sqlite3") as db:
            self.assertEqual(db.execute("SELECT count(*) FROM operations").fetchone()[0], 1)
        self.assertEqual((self.p.ws / "marker").read_text(), "once\n")

    def test_one_time_login_listener_cancellation_and_denial(self):
        a = self.c
        b = Client(self.p, "gui")

        def start(client):
            url = urlsplit(client.control("login", profile=None)["url"])
            self.assertEqual((url.scheme, url.netloc, url.path),
                             ("https", "auth.openai.com", "/api/accounts/authorize"))
            params = parse_qs(url.query)
            self.assertEqual(params["client_id"], ["dynamic_agent_client"])
            self.assertIn("chatgpt.tokens.use.direct", params["scope"][0].split())
            self.assertNotIn("code_verifier", params)
            redirect = urlsplit(params["redirect_uri"][0])
            self.assertEqual((redirect.scheme, redirect.hostname, redirect.path),
                             ("http", "127.0.0.1", "/auth/callback"))
            self.assertNotIn(params["state"][0], json.dumps(b.snapshot()))
            return params, redirect.port

        def closed(port):
            for _ in range(100):
                with socket.socket() as s:
                    if s.connect_ex(("127.0.0.1", port)) != 0:
                        return
                time.sleep(.01)
            self.fail("listener still open")

        first, port = start(a)
        self.assertTrue(a.snapshot()["account"]["login_pending"])
        self.assertFalse(b.snapshot()["account"]["login_pending"])
        self.assertNotIn(first["state"][0], json.dumps(a.view))
        with self.assertRaises(RpcError):
            a.control("login", profile=None)
        b.takeover()
        closed(port)
        self.assertFalse(a.snapshot()["account"]["login_pending"])
        second, port = start(b)
        self.assertEqual(first["ext_agent_host_id"], second["ext_agent_host_id"])
        for key in ("state", "nonce", "code_challenge"):
            self.assertNotEqual(first[key], second[key])
        b.control("login_cancel")
        closed(port)
        self.assertFalse(b.snapshot()["account"]["login_pending"])
        third, port = start(b)
        for query in (first["state"][0], third["state"][0]):
            browser = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
            browser.request("GET", "/auth/callback?error=access_denied&state=" + query)
            response = browser.getresponse()
            self.assertEqual(response.status, 400)
            self.assertNotIn(query.encode(), response.read())
            browser.close()
        closed(port)
        v = b.wait(lambda v: "登录失败" in v["account"]["status"])
        self.assertFalse(v["account"]["signed_in"])
        self.assertFalse(v["events"])
        self.assertNotIn(third["state"][0], (self.p.state / "accounts.json").read_text())

    def test_two_extensions_and_capability_intersection(self):
        c = self.c
        code = plugin("return (await t.perform('cmd',{kind:'command',program:'true',args:[]})).status")
        enable(c, self.p.package(code))
        read_only = self.p.package(
            "export default {id:'viewer',activate(c){c.action({id:'view',title:'View',"
            "description:'Read only',run:async()=> 'available'})}}",
            plugin_id="viewer", provides=(), capabilities=("read",))
        enable(c, read_only)
        c.control("mode", mode="code")
        c.start("test")
        self.assertEqual(c.ended()["text"], "denied")
        c.start("", "view")
        self.assertEqual(c.ended()["text"], "available")
        before = c.view["generation"]
        # A broken upgrade cannot change the enabled combination or add tools.
        with self.assertRaises(RpcError):
            enable(c, self.p.package("throw Error('stop')", plugin_id="viewer", provides=(), version="1.0.1"))
        self.assertEqual(c.snapshot()["generation"], before)
        c.start("", "view")
        self.assertEqual(c.ended()["text"], "available")
        c.control("disable", package="viewer")
        self.assertNotIn("viewer", c.snapshot()["catalog"]["plugins"])
        with self.assertRaises(RpcError):
            c.start("", "view")
        c.start("test")
        c.pending()
        c.decide()
        self.assertEqual(c.ended()["text"], "ok")

    def test_archive_rejects_truncation_and_trailing_payloads(self):
        c = self.c
        path = self.p.package(plugin("return 'test'"))
        data = path.read_bytes()
        for corrupt in [data[:-6], data + b"trailing", data + data,
                        gzip.compress(gzip.decompress(data) + b"trailing" + bytes(1024))]:
            path.write_bytes(corrupt)
            with self.assertRaises(RpcError):
                install(c, path)
        self.assertEqual(c.snapshot()["installed"], [])

    def test_builtin_composition_survives_restart_and_rollback(self):
        c, b = self.c, Client(self.p, "gui")
        c.control("disable", package="builtin:model")
        v = b.snapshot()
        self.assertNotIn("model", v["catalog"]["plugins"])
        self.assertNotIn("coding", v["catalog"]["plugins"])
        self.assertNotIn("skills", v["catalog"]["plugins"])
        self.assertFalse(v["catalog"]["loop"])
        c.snapshot()
        c.start("", "inspect")
        self.assertIn("notes.txt", c.ended()["text"])
        c.control("disable", package="builtin:cordihost")
        self.assertNotIn("phone", {a["id"] for a in b.snapshot()["catalog"]["actions"]})
        self.p.stop()
        self.p.run()
        c = Client(self.p)
        self.assertEqual(c.view["settings"]["disabled"], ["cordihost", "model"])
        c.control("rollback", trust=True)
        self.assertEqual(c.snapshot()["settings"]["disabled"], ["model"])
        c.control("enable", package="builtin:model", trust=False)
        self.assertTrue(c.snapshot()["catalog"]["loop"])
        self.assertIn("skills", c.view["catalog"]["plugins"])
        c.control("disable", package="builtin:tools")
        self.assertFalse(c.snapshot()["catalog"]["tools"])
        with self.assertRaises(RpcError):
            c.control("enable", package="builtin:fake", trust=False)
        c.control("disable", package=None)
        self.assertIn("edit_file", c.snapshot()["catalog"]["tools"])

    def test_queue_cancellation_and_memory_restart(self):
        self.p.stop()
        self.p.run("--memory")
        c = Client(self.p, "tui", "private")
        b = Client(self.p, "gui", "queued")
        c.control("mode", mode="code")
        c.start("echo once >> log", "run")
        c.pending()
        queued = b.start("", "inspect")
        b.wait(lambda v: v["phase"] == "排队中")
        b.control("cancel", turn=queued)
        self.assertEqual(b.ended()["kind"], "cancelled")
        self.assertIsNone(b.view["worker"])
        c.decide()
        c.ended()
        b.start("", "inspect")
        self.assertIn("log", b.ended()["text"])
        self.assertEqual((self.p.ws / "log").read_text(), "once\n")
        self.p.stop()
        self.p.run("--memory")
        self.assertEqual(Client(self.p, "cli", "private").view["events"], [])

    def test_review_restore_conflicts_and_session_isolation(self):
        a = self.c
        enable(a, PACKAGE)
        a.control("mode", mode="code")
        file = self.p.ws / "parser.py"
        before = file.read_text()
        a.start("fix")
        for _ in range(4):
            a.pending()
            a.decide()
        self.assertIn("均通过", a.ended()["text"])
        after = file.read_text()
        self.assertNotEqual(after, before)
        self.p.stop()
        self.p.run()
        a = Client(self.p)
        a.start("", "changes")
        records = a.ended()["text"].splitlines()
        self.assertIn("parser.py", records[1])
        edit, create = records[1][:12], records[2][:12]
        a.start(edit, "changes")
        self.assertIn("+    return [line", a.ended()["text"])
        a.start(create, "restore")
        self.assertIn("不会自动删除", a.ended()["text"])
        self.assertTrue((self.p.ws / "test_blank.py").exists())
        other = Client(self.p, "gui", "second")
        other.start(edit, "changes")
        self.assertIn("本会话没有", other.ended()["text"])
        other.close()
        a.start(edit, "restore")
        self.assertIn("-    return [line", a.pending()["preview"])
        a.decide(False)
        a.ended()
        self.assertEqual(after, file.read_text())
        a.start(edit, "restore")
        a.pending()
        file.write_text("user change\n")
        a.decide()
        a.ended()
        self.assertEqual(file.read_text(), "user change\n")
        a.start(edit, "restore")
        self.assertIn("不能覆盖", a.ended()["text"])
        file.write_text(after)
        a.start(edit, "restore")
        a.pending()
        a.decide()
        self.assertIn("已恢复", a.ended()["text"])
        self.assertEqual(before, file.read_text())
        a.start("", "changes")
        reverse = a.ended()["text"].splitlines()[1][:12]
        self.assertNotEqual(reverse, edit)
        a.start(reverse, "restore")
        a.pending()
        a.decide()
        a.ended()
        self.assertEqual(after, file.read_text())
        self.assertEqual((self.p.ws / "notes.txt").read_text(), "unrelated changes\n")

    def test_repeated_takeovers_do_not_spawn_or_replay(self):
        a, b = self.c, Client(self.p, "gui")
        a.control("mode", mode="code")
        a.start("echo approved >> log", "run")
        gate = a.pending()
        pid = a.view["worker"]
        tickets = {gate["ticket"]}
        for _ in range(30):
            b.snapshot()
            b.takeover()
            self.assertEqual(b.view["pending"]["operation"], gate["operation"])
            self.assertEqual(b.view["worker"], pid)
            self.assertNotIn(b.view["pending"]["ticket"], tickets)
            tickets.add(b.view["pending"]["ticket"])
            with self.assertRaises(RpcError):
                a.decide()
            a, b = b, a
        self.assertFalse((self.p.ws / "log").exists())
        a.decide()
        a.ended()
        self.assertEqual((self.p.ws / "log").read_text(), "approved\n")

    def test_route_changes_are_never_implicit(self):
        p = self.p
        p.stop()
        p.env["CORDIACT_API_BASE"] = "http://127.0.0.1:3111/v1"
        p.run()
        a = Client(p)
        a.control("model", provider="api", model="fixture")
        p.stop()
        p.env["CORDIACT_API_BASE"] = "http://127.0.0.1:3222/v1"
        p.run()
        b = Client(p)
        with self.assertRaisesRegex(RpcError, "目的地"):
            b.start("test")
        self.assertFalse(b.snapshot()["events"])
        b.control("model", provider="offline", model="")
        b.start("", "inspect")
        self.assertIn("notes.txt", b.ended()["text"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
