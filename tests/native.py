"""End-to-end handoff using the real Ratatui and Iced clients under Xvfb."""
import hashlib
import os
from pathlib import Path
import subprocess
import time
import unittest

from screen import capture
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

    def submit(self, line):
        x("type", "--delay", 24, "--", line)
        x("key", "Return")

    def close(self):
        if self.process.poll() is None:
            self.process.terminate()
        self.process.wait(timeout=5)


class Handoff(unittest.TestCase):
    def case(self, sender):
        digests = hashes()
        p = Project()
        self.addCleanup(p.close)
        p.run()
        setup = Client(p)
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
        shots.mkdir(parents=True, exist_ok=True)
        if sender == "gui":
            capture(shots / "workbench.png")
            gui.submit("/code")
        else:
            terminal.send("/code\r")
        terminal.drain(.45)
        monitor.wait(lambda v: v["settings"]["mode"] == "code")
        if sender == "gui":
            gui.submit("Fix blank lines")
        else:
            terminal.send("修复空行解析，添加回归测试\r")
        approvals = []
        for index in range(4):
            gate = monitor.pending()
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
        self.assertIn("均通过", last["text"])
        self.assertIn("if line.strip()", (p.ws / "parser.py").read_text())
        self.assertEqual((p.ws / "notes.txt").read_text(), "unrelated changes\n")
        self.assertEqual(digests, hashes())
        terminal.drain(1)
        capture(shots / f"result-{sender}.png")
        if sender == "gui":
            gui.click(82, 476)
            time.sleep(.8)
            capture(shots / "plugin-manager.png")

    def test_terminal_initiates(self):
        self.case("tui")

    def test_desktop_initiates(self):
        self.case("gui")


if __name__ == "__main__":
    unittest.main(verbosity=2)
