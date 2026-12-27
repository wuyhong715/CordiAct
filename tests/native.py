"""End-to-end handoff using the real Ratatui and Iced clients under Xvfb."""
import hashlib
from http.server import ThreadingHTTPServer
import json
import os
import select
import signal
import shutil
from pathlib import Path
import subprocess
import threading
import time
import unittest

from screen import capture, pixel, region_checksum
from models import Fixture, repair_reply
from sessions import BIN, Client, Project, PACKAGE, enable
from terminal import Terminal


def hashes():
    return [hashlib.sha256((BIN / name).read_bytes()).hexdigest()
            for name in ("cordiact", "cordiact-gui", "cordiactd")]


def x(*args):
    return subprocess.check_output(["xdotool", *map(str, args)], text=True, timeout=8).strip()


class Window:
    def __init__(self, project):
        self.process = subprocess.Popen([BIN / "cordiact-gui", "-C", project.ws], env=project.env)
        try:
            self.id = x("search", "--sync", "--onlyvisible", "--pid", self.process.pid,
                        "--name", "^CordiAct$").splitlines()[0]
            x("windowfocus", self.id)
            x("mousemove", "--window", self.id, 225, 63)
            time.sleep(1.3)
        except Exception:
            self.close()
            raise

    def click(self, left, top):
        x("mousemove", "--window", self.id, left, top)
        time.sleep(.22)
        x("click", "1")
        time.sleep(.35)
        x("mousemove", "--window", self.id, 225, 63)

    def wait_pixel(self, left, top, color, seconds=8):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            value = pixel(left, top)
            if value == color:
                return
            time.sleep(.1)
        raise AssertionError(f"Expected {color:#08x} at ({left},{top}), got {value:#08x}")

    def submit(self, line):
        x("type", "--delay", 24, "--", line)
        x("key", "Return")

    def close(self):
        if self.process.poll() is None:
            self.process.terminate()
        self.process.wait(timeout=5)


def pss(pid):
    for line in Path(f"/proc/{pid}/smaps_rollup").read_text().splitlines():
        if line.startswith("Pss:"):
            return int(line.split()[1])
    raise AssertionError("PSS unavailable")


class Handoff(unittest.TestCase):
    def test_permission_controls_draft_and_connection_scope(self):
        p = Project(CORDIACT_API_BASE="http://127.0.0.1:31575/v1")
        self.addCleanup(p.close)
        p.run()
        gui = Window(p)
        self.addCleanup(gui.close)
        monitor = Client(p, observe=True)
        monitor.wait(lambda v: v["controller"] == "gui")
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens")) / "permissions"
        shots.mkdir(parents=True, exist_ok=True)
        gui.wait_pixel(4, 280, 0xF2F4F0)
        x("type", "--delay", 35, "--", "/set-plan preserved")
        x("key", "F6")
        gui.wait_pixel(370, 165, 0xDFF2E8)
        capture(shots / "permissions.png")
        x("key", "F4")
        gui.wait_pixel(4, 280, 0x111415)
        capture(shots / "permissions-dark.png")
        x("key", "F4")
        gui.wait_pixel(4, 280, 0xF2F4F0)
        gui.click(400, 260)
        monitor.wait(lambda v: v["settings"]["permissions"] == "workspace")
        gui.wait_pixel(370, 260, 0xDFF2E8)
        gui.click(905, 416)
        gui.wait_pixel(303, 229, 0xDFF2E8)
        x("type", "--delay", 35, "--", "review-only")
        x("key", "Return")
        monitor.wait(lambda v: v["settings"]["reviewer"] is not None)
        self.assertEqual(monitor.view["settings"]["reviewer"]["model"], "review-only")
        self.assertEqual(monitor.view["settings"]["model"], "")
        self.assertTrue(monitor.view["reviewer_ready"])
        time.sleep(.3)
        capture(shots / "reviewer.png")
        x("key", "Escape")
        gui.wait_pixel(370, 260, 0xDFF2E8)
        gui.click(410, 352)
        gui.wait_pixel(260, 130, 0xFCEBE8)
        capture(shots / "confirm-full.png")
        self.assertEqual(monitor.snapshot()["settings"]["permissions"], "workspace")
        gui.click(888, 382)
        monitor.wait(lambda v: v["settings"]["permissions"] == "full")
        gui.wait_pixel(370, 352, 0xFCEBE8)
        x("key", "Escape")
        gui.wait_pixel(18, 355, 0xD8EBE1)
        x("key", "Return")
        monitor.wait(lambda v: v["plan"]["text"] == "preserved")
        self.assertEqual(monitor.view["settings"]["permissions"], "full")
        monitor.takeover()
        self.assertEqual(monitor.view["settings"]["permissions"], "workspace")
        self.assertTrue(monitor.view["reviewer_ready"])

    def test_theme_sidebar_and_command_search(self):
        """Visual state and action insertion on an unmodified offline project."""
        p = Project()
        self.addCleanup(p.close)
        p.run()
        gui = Window(p)
        self.addCleanup(gui.close)
        monitor = Client(p, observe=True)
        monitor.wait(lambda v: v["controller"] == "gui")
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens")) / "workbench"
        shots.mkdir(parents=True, exist_ok=True)
        gui.wait_pixel(4, 280, 0xF2F4F0)
        gui.wait_pixel(700, 80, 0xFDFDFB)
        self.assertFalse(monitor.view["memory"]["enabled"])
        self.assertEqual(monitor.view["memory"]["learn"], "off")
        capture(shots / "welcome.png")
        gui.click(844, 28)
        gui.wait_pixel(4, 280, 0x111415)
        gui.wait_pixel(700, 80, 0x181B1C)
        capture(shots / "dark.png")
        self.assertEqual((p.state / "appearance").read_text().strip(), "dark")
        x("key", "ctrl+b")
        gui.wait_pixel(4, 280, 0x181B1C)
        x("key", "F4")
        gui.wait_pixel(4, 280, 0xFDFDFB)
        x("key", "ctrl+b")
        gui.wait_pixel(4, 280, 0xF2F4F0)
        # Account text must be painted on first entry, including areas
        # previously left blank by the welcome screen.
        gui.click(82, 565)
        gui.wait_pixel(256, 137, 0xF2F4F0)
        time.sleep(.4)
        capture(shots / "account.png")
        account = region_checksum(240, 208, 380, 58)
        for color in (0x181B1C, 0xFDFDFB):
            x("key", "F4")
            gui.wait_pixel(700, 80, color)
        self.assertEqual(account, region_checksum(240, 208, 380, 58))
        # Wait for the actual page, not an assumed rendering delay. Software
        # rendering can lag behind the session on small or busy machines.
        x("key", "Escape")
        gui.wait_pixel(18, 355, 0xD8EBE1)  # Current session selected
        x("key", "ctrl+k")
        gui.wait_pixel(639, 224, 0xDFF2E8)  # First command highlighted
        capture(shots / "commands.png")
        x("type", "--delay", 40, "read")
        x("key", "Return")
        gui.wait_pixel(18, 355, 0xD8EBE1)
        self.assertFalse(monitor.snapshot()["events"])
        gui.submit("parser.py")
        monitor.wait(lambda v: not v["turn"] and any("def records" in e["text"] for e in v["events"]))
        self.assertEqual(monitor.view["events"][0]["text"], "/read parser.py")
        gui.wait_pixel(832, 270, 0xF2F4F0)  # File block
        gui.wait_pixel(924, 548, 0x0B7257)  # Send available
        capture(shots / "conversation.png")
        x("key", "F5")
        gui.wait_pixel(17, 213, 0xD8EBE1)  # Task log selected
        capture(shots / "activity.png")
        x("key", "Escape")
        gui.wait_pixel(924, 548, 0x0B7257)
        # Opening the palette with a real draft must not overwrite it.
        x("type", "--delay", 40, "/set-plan Keep")
        x("key", "ctrl+k")
        gui.wait_pixel(639, 224, 0xDFF2E8)
        x("key", "Down", "Return")
        gui.wait_pixel(655, 63, 0xFFF2DC)  # Existing draft notice
        gui.submit(" this draft")
        monitor.wait(lambda v: v["plan"]["text"] == "Keep this draft")
        self.assertIsNone(gui.process.poll())

    def test_welcome_title_repaints_when_takeover_notice_moves_it(self):
        """The centered title must be intact before and after dismissing the banner."""
        p = Project()
        self.addCleanup(p.close)
        p.run()
        # Another session has already consumed the first global event ID.
        Client(p, session="inspect").control("set_plan", base="0", text="Inspect first")
        owner = Client(p)
        gui = Window(p)
        self.addCleanup(gui.close)
        # CordiHost's 1024 x 640 desktop reserves its taskbar and title bar.
        x("windowsize", gui.id, 1000, 573)
        gui.wait_pixel(700, 580, 0)
        gui.click(952, 27)
        owner.wait(lambda v: v["controller"] == "gui")
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens")) / "workbench"
        shots.mkdir(parents=True, exist_ok=True)
        for name, background in (("taken", 0xDFF2E8), ("dismissed", 0xFDFDFB)):
            if name == "dismissed":
                x("key", "Escape")
            gui.wait_pixel(655, 63, background)
            capture(shots / f"welcome-{name}.png")
            title = region_checksum(406, 233, 400, 66)
            # A theme change forces the reference frame to be painted in full.
            for paper in (0x181B1C, 0xFDFDFB):
                x("key", "F4")
                gui.wait_pixel(680, 36, paper)
            self.assertEqual(title, region_checksum(406, 233, 400, 66), name)
        self.assertFalse(owner.snapshot()["events"])
        gui.submit("/read parser.py")
        view = owner.wait(lambda v: not v["turn"] and any("def records" in e["text"] for e in v["events"]))
        self.assertEqual(view["first_event_seq"], view["events"][0]["seq"])
        self.assertNotEqual(view["first_event_seq"], "1")
        # The first prompt starts at the top, with no empty history button above.
        gui.wait_pixel(876, 81, 0xDFF2E8)
        gui.wait_pixel(832, 270, 0xF2F4F0)
        capture(shots / "first-turn.png")
        # A second transfer must clear the success notice without requiring Escape.
        owner.takeover()
        gui.wait_pixel(935, 20, 0x0B7257)
        gui.click(952, 27)
        owner.wait(lambda v: v["controller"] == "gui")
        gui.wait_pixel(655, 63, 0xDFF2E8)
        owner.takeover()
        gui.wait_pixel(655, 63, 0xFDFDFB)
        gui.wait_pixel(935, 20, 0x0B7257)

    def test_compact_review_requires_last_page_and_allows_denial(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        setup = Client(p)
        setup.control("mode", mode="code")
        setup.start("printf blocked > declined # " + "page " * 1900, "run")
        pending = setup.pending()
        self.assertGreater(len(pending["preview"]), 8192)
        gui = Window(p)
        self.addCleanup(gui.close)
        gui.click(952, 27)
        setup.wait(lambda v: v["controller"] == "gui")
        x("windowsize", gui.id, 546, 390)
        time.sleep(1.4)
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens")) / "workbench"
        shots.mkdir(parents=True, exist_ok=True)
        capture(shots / "compact-review.png")
        # The first page of a long preview is never enough for approval.
        gui.click(482, 360)
        self.assertEqual(setup.pending()["operation"], pending["operation"])
        self.assertFalse((p.ws / "declined").exists())
        gui.click(386, 360)
        result = setup.ended()
        self.assertIn("拒绝", result["text"])
        self.assertTrue(any(e["kind"] == "denied" and e["turn"] == result["turn"]
                            for e in setup.view["events"]))
        self.assertFalse((p.ws / "declined").exists())

    def test_memory_and_team_panels(self):
        """Exercise the native controls, including ephemeral controller-only notes."""
        from collaboration import board, submit
        p = Project()
        self.addCleanup(p.close)
        p.run()
        c = Client(p)
        submit(c, "/memory on")
        submit(c, "/remember 本项目使用 python3 -m unittest -v 运行回归测试。")
        submit(c, "/memory unpin 1")
        submit(c, "我偏好把用户可见的提示写成简体中文。")
        board(c, "new 检查文本解析器对空行的处理", "add reader --plan 核对解析逻辑",
              "add reviewer --plan 阅读回归测试", "task reader /read parser.py",
              "task reviewer /search test", "task * --after=1,2 /inspect",
              "msg all 只读核对，结论请注明来源。")
        c.close()
        monitor = Client(p, observe=True)
        monitor.wait(lambda v: not v["controller"])
        gui = Window(p)
        self.addCleanup(gui.close)
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens")) / "collaboration"
        shots.mkdir(parents=True, exist_ok=True)
        gui.click(84, 174)
        monitor.wait(lambda v: not v["turn"] and v["events"][-1]["text"].startswith("已查看或管理"))
        self.assertFalse(monitor.view.get("memory_notes"))
        time.sleep(1.8)
        capture(shots / "memory.png")
        self.assertEqual(monitor.view["memory"]["saved"], 2)
        self.assertIsNone(monitor.view["pending"])
        # Pin an automatically generated entry from the controller-only page.
        previous = monitor.view["events"][-1]["seq"]
        gui.click(795, 388)
        monitor.wait(lambda v: not v["turn"] and v["events"][-1]["seq"] != previous)
        import sqlite3
        with sqlite3.connect(p.state / "sessions.sqlite3") as db:
            self.assertEqual(db.execute("SELECT pinned FROM memories WHERE origin='user'").fetchone(), (1,))
        # Pinning and updating the setting keep this panel open.
        time.sleep(1.6)
        gui.click(405, 230)
        monitor.wait(lambda v: not v["turn"] and v["memory"]["learn"] == "off")
        self.assertTrue(monitor.view["memory"]["enabled"])
        time.sleep(1.4)
        self.assertFalse(monitor.snapshot().get("memory_notes"))
        gui.click(797, 154)
        capture(shots / "settings.png")
        gui.click(797, 154)
        x("key", "F2")
        gui.wait_pixel(17, 134, 0xD8EBE1)
        capture(shots / "plan.png")
        gui.click(887, 153)
        monitor.wait(lambda v: not v["turn"] and all(t["status"] == "done" for t in v["team"]["tasks"]))
        self.assertIn("def records", monitor.view["team"]["tasks"][0]["result"])
        gui.wait_pixel(899, 216, 0x0B7257)  # Filled end of the progress bar
        capture(shots / "team.png")
        for left, active, name in ((341, 312, "members"), (409, 386, "messages"), (270, 247, "tasks")):
            gui.click(left, 267)
            gui.wait_pixel(active, 267, 0xDFF2E8)
            capture(shots / f"{name}.png")
        gui.click(84, 134)
        x("windowsize", gui.id, 546, 390)
        time.sleep(.6)
        capture(shots / "compact-team.png")
        x("key", "F3")
        time.sleep(.8)
        capture(shots / "compact-memory.png")
        self.assertIsNone(gui.process.poll())

    def test_terminal_window_review_and_results(self):
        """Drive the installed terminal emulator so captures include the PTY."""
        p = Project()
        self.addCleanup(p.close)
        p.run()
        setup = Client(p)
        enable(setup, PACKAGE)
        setup.control("mode", mode="code")
        setup.close()
        monitor = Client(p, observe=True)
        monitor.wait(lambda v: not v["controller"])
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens")) / "terminal"
        shots.mkdir(parents=True, exist_ok=True)
        proc = subprocess.Popen([
            "xterm", "-geometry", "96x27+0+0", "-u8", "-fa", "DejaVu Sans Mono",
            "-fw", "WenQuanYi Micro Hei Mono", "-fs", "12", "-fg", "#e2e9f0",
            "-bg", "#111c27", "-tn", "xterm-256color", "-title", "CordiAct PTY",
            "-e", BIN / "cordiact", "-C", p.ws
        ], env=p.env)

        def close():
            if proc.poll() is None:
                proc.terminate()
            proc.wait(timeout=5)

        self.addCleanup(close)
        window = x("search", "--sync", "--onlyvisible", "--name", "CordiAct PTY").splitlines()[0]
        x("windowfocus", window)
        monitor.wait(lambda v: v["controller"] == "tui")
        time.sleep(.6)
        capture(shots / "welcome.png")
        x("key", "ctrl+k")
        time.sleep(.4)
        capture(shots / "commands.png")
        x("key", "Escape")
        time.sleep(.3)
        x("type", "--delay", 24, "--", "Fix blank lines")
        x("key", "Return")
        for i, change in enumerate(("test_blank.py", "python3", "parser.py", "python3")):
            gate = monitor.pending()
            self.assertIn(change, gate["preview"])
            time.sleep(.75)
            capture(shots / f"approval-{i}.png")
            x("key", "n", "n", "1", "Return")
            monitor.wait(lambda v: not v["pending"] or v["pending"]["operation"] != gate["operation"])
        self.assertIn("均通过", monitor.ended()["text"])
        self.assertIn("if line.strip()", (p.ws / "parser.py").read_text())
        time.sleep(.7)
        capture(shots / "result.png")
        x("key", "ctrl+d")
        self.assertEqual(proc.wait(timeout=5), 0)

    def test_first_client_keeps_display_until_window_opens(self):
        """A fresh server must not lose its last client between probe and winit."""
        p = Project()
        self.addCleanup(p.close)
        p.run()
        observer = Client(p, observe=True)

        def stop(process):
            if process.poll() is None:
                process.terminate()
            process.wait(timeout=8)

        # Terminate on reset to turn the short disconnect into a reliable failure.
        server = subprocess.Popen(
            ["Xvfb", "-displayfd", "1", "-nolisten", "tcp", "-terminate",
             "-screen", "0", "1024x640x24"], stdout=subprocess.PIPE, text=True)
        self.addCleanup(server.stdout.close)
        self.addCleanup(stop, server)
        self.assertTrue(select.select([server.stdout], [], [], 8)[0])
        display = server.stdout.readline().strip()
        self.assertTrue(display.isdigit(), display)
        env = dict(p.env, DISPLAY=f":{display}")
        gui = subprocess.Popen([BIN / "cordiact-gui", "-C", p.ws], env=env)
        self.addCleanup(stop, gui)

        def attached(view):
            self.assertIsNone(gui.poll(), "GUI exited before attaching to the session")
            self.assertIsNone(server.poll(), "Display closed between X11 connections")
            return view["controller"] == "gui"

        # xdotool is also an X client. Only connect it once Iced has booted.
        observer.wait(attached)
        window = subprocess.check_output(
            ["xdotool", "search", "--sync", "--onlyvisible", "--pid", str(gui.pid),
             "--name", "^CordiAct$"], env=env, timeout=8)
        self.assertTrue(window.strip())
        stop(gui)
        self.assertEqual(server.wait(timeout=8), 0)

    def test_doctor_finds_display_and_skips_user_state(self):
        p = Project()
        self.addCleanup(p.close)
        data = json.loads(subprocess.check_output(
            [BIN / "cordiact", "doctor", "--json"], text=True, timeout=20, env=p.env))
        self.assertTrue(data["ok"])
        self.assertTrue(data["x11"])
        self.assertIsNone(data["x11_missing_library"])
        self.assertFalse(p.state.exists())
        if os.environ.get("CORDIACT_MEASURE_GUEST") == "1":
            self.check_missing_keyboard_library(p)

    def check_missing_keyboard_library(self, p):
        # Probe a disposable incomplete copy, leaving the installed package intact.
        source = (BIN / "cordiact-gui").resolve().parents[1]
        copy = p.root / "incomplete"
        shutil.copytree(source / "bin", copy / "bin")
        modules = copy / "lib/cordiact"
        (modules / "x11").mkdir(parents=True)
        for name in ("node", "agent.mjs", "catalog.json", "x11/libxkbcommon.so.0"):
            (modules / name).symlink_to(source / "lib/cordiact" / name)
        gui = subprocess.run([copy / "bin/cordiact-gui", "-C", p.ws], env=p.env, timeout=12,
                             text=True, capture_output=True)
        self.assertEqual(gui.returncode, 3)
        self.assertIn("libxkbcommon-x11.so.0", gui.stderr)
        self.assertNotIn("panicked", gui.stderr)
        doctor = json.loads(subprocess.check_output(
            [copy / "bin/cordiact", "doctor", "--json"], text=True, timeout=20, env=p.env))
        self.assertTrue(doctor["ok"])
        self.assertFalse(doctor["x11"])
        self.assertEqual(doctor["x11_missing_library"], "libxkbcommon-x11.so.0")
        self.assertFalse(p.state.exists())

    def test_edit_rejected_plan_without_retyping(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        gui = Window(p)
        self.addCleanup(gui.close)
        observer = Client(p, observe=True)
        gui.submit("/set-plan Fix")
        observer.wait(lambda v: v["plan"]["revision"] == "1")
        time.sleep(.4)
        gui.submit("/set-plan Fix")
        time.sleep(.8)
        gui.submit(" parser")
        observer.wait(lambda v: v["plan"] == {"revision": "2", "text": "Fix parser"})
        self.assertEqual([e["kind"] for e in observer.view["events"]], ["plan", "plan"])

    def test_type_while_waiting_for_acknowledgement(self):
        """A slow acknowledgement must not join a new draft to the previous command."""
        p = Project()
        self.addCleanup(p.close)
        p.run()
        gui = Window(p)
        self.addCleanup(gui.close)
        observer = Client(p, observe=True)
        observer.wait(lambda v: v["controller"] == "gui")
        gui.wait_pixel(296, 410, 0xDFF2E8)
        p.daemon.send_signal(signal.SIGSTOP)
        try:
            gui.submit("/code")
            gui.submit("/set-plan Fix")
            gui.wait_pixel(655, 63, 0xFFF2DC)  # Second submission held for explicit retry
        finally:
            p.daemon.send_signal(signal.SIGCONT)
        observer.wait(lambda v: v["settings"]["mode"] == "code")
        x("key", "Escape")
        gui.wait_pixel(346, 410, 0xDFF2E8)
        self.assertFalse(observer.snapshot()["events"])
        gui.submit(" parser")
        observer.wait(lambda v: v["plan"] == {"revision": "1", "text": "Fix parser"})
        self.assertEqual([e["kind"] for e in observer.view["events"]], ["plan"])

    def case(self, sender, official=False):
        digests = hashes()
        p = Project()
        self.addCleanup(p.close)
        if official:
            self.requests = []
            self.reply = repair_reply
            server = ThreadingHTTPServer(("127.0.0.1", 0), Fixture)
            server.case = self
            self.addCleanup(server.server_close)
            self.addCleanup(server.shutdown)
            threading.Thread(target=server.serve_forever, daemon=True).start()
            p.env.update(CORDIACT_API_BASE=f"http://127.0.0.1:{server.server_port}/v1")
        p.run()
        setup = Client(p)
        if official:
            setup.control("model", provider="api", model="local-fixture")
        else:
            enable(setup, PACKAGE)
        setup.close()
        monitor = Client(p, "test", observe=True)
        monitor.wait(lambda v: not v["controller"])
        if sender == "gui":
            gui = Window(p)
            self.addCleanup(gui.close)
        terminal = Terminal(p)
        self.addCleanup(terminal.close)
        terminal.ready("观察" if sender == "gui" else "就绪")
        if sender == "tui":
            gui = Window(p)
            self.addCleanup(gui.close)
        self.assertEqual(monitor.snapshot()["controller"], sender)
        pid = monitor.view["worker"]
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens"))
        if official:
            shots = shots / "official"
        shots.mkdir(parents=True, exist_ok=True)
        terminal.output.clear()
        if sender == "gui":
            capture(shots / "workbench.png")
            gui.submit("/code")
        else:
            terminal.send("/code\r")
        # The daemon can change mode before the initiating editor has processed
        # its reply. Wait for the rendered mode on the actual clients.
        terminal.ready("允许提议修改")
        monitor.wait(lambda v: v["settings"]["mode"] == "code")
        prompt = "Fix blank lines" if sender == "gui" else "修复空行解析，添加回归测试"
        if sender == "gui":
            gui.wait_pixel(346, 410, 0xDFF2E8)
            gui.submit(prompt)
        else:
            terminal.send(prompt + "\r")
            terminal.ready("等待审批")
        approvals = []
        for index in range(4):
            gate = monitor.pending()
            if not index:
                self.assertEqual(monitor.view["events"][0]["text"], prompt)
                if official:
                    pid = monitor.view["worker"]
            self.assertIsNotNone(pid)
            approvals.append(gate["operation"])
            terminal.drain(.75)
            # Hand off once before creating the test and again before editing.
            if index in (0, 2):
                target = "gui" if monitor.view["controller"] == "tui" else "tui"
                if target == "gui":
                    time.sleep(1.8)
                    capture(shots / f"handoff-{index}.png")
                    gui.click(952, 27)
                    time.sleep(.8)
                    capture(shots / f"taken-{index}.png")
                else:
                    terminal.send("3\r")
                monitor.wait(lambda v: v["controller"] == target)
                self.assertEqual(monitor.pending()["operation"], gate["operation"])
                terminal.drain(.85)
            self.assertEqual(monitor.view["worker"], pid)
            if monitor.view["controller"] == "gui":
                time.sleep(.85)
                capture(shots / f"approval-{index}.png")
                gui.click(935, 559)
            else:
                terminal.send("nnnnnnnnn1\r")
                terminal.drain(.4)
            monitor.wait(lambda v: not v["pending"] or v["pending"]["operation"] != gate["operation"])
        last = monitor.ended()
        self.assertEqual(len(set(approvals)), 4)
        self.assertIn("复验通过" if official else "均通过", last["text"])
        if official:
            self.assertEqual(len(self.requests), 6)
        rows = [e for e in monitor.view["events"] if e["turn"] == last["turn"]]
        self.assertEqual(sum("退出码 1" in e["text"] for e in rows), 1)
        self.assertEqual(sum("退出码 0" in e["text"] for e in rows), 1)
        self.assertIn("if line.strip()", (p.ws / "parser.py").read_text())
        self.assertEqual((p.ws / "notes.txt").read_text(), "unrelated changes\n")
        self.assertEqual(digests, hashes())
        terminal.drain(1)
        capture(shots / f"result-{sender}.png")
        if os.environ.get("CORDIACT_MEASURE_GUEST") == "1":
            private = (BIN / "cordiact-gui").resolve().parents[1] / "lib/cordiact/x11"
            maps = Path(f"/proc/{gui.process.pid}/maps").read_text().splitlines()
            for soname in ("libxkbcommon-x11.so.0", "libxkbcommon.so.0", "libxcb-xkb.so.1"):
                self.assertTrue(any(line.endswith(str(private / soname)) for line in maps), soname)
            print("The workbench loaded all three keyboard libraries from the verified package.")
            # An observation for regression tracking. This does not measure AVF.
            def measure(pids):
                terminal.drain(30)
                self.assertEqual(monitor.snapshot()["worker"], pid)
                return {name: pss(process) for name, process in pids.items()}
            pids = {"daemon": p.daemon.pid, "agent": pid, "terminal": terminal.process.pid}
            both = measure({**pids, "gui": gui.process.pid})
            gui.close()
            terminal_only = measure(pids)
            result = {"unit": "KiB PSS", "idle_seconds": 30, "dual": both, "terminal": terminal_only,
                      "environment": "Debian 13 ARM64 container, Xvfb, installed build", "official": official}
            (shots / "idle.json").write_text(json.dumps(result, indent=2) + "\n")
            print(json.dumps(result))
            return
        if sender == "gui":
            gui.click(82, 255)
            time.sleep(.8)
            capture(shots / "plugin-manager.png")

    def test_terminal_initiates(self):
        self.case("tui")

    def test_desktop_initiates(self):
        self.case("gui")

    def test_official_terminal_initiates(self):
        self.case("tui", official=True)

    def test_official_desktop_initiates(self):
        self.case("gui", official=True)


if __name__ == "__main__":
    unittest.main(verbosity=2)
