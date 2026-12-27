"""A narrow PTY and direct keyboard events. Bracketed paste must never approve."""
import fcntl
import os
import pty
import re
import select
import signal
import struct
import subprocess
import termios
import time
import unittest

from sessions import BIN, Client, Project


class Terminal:
    def __init__(self, project):
        self.master, slave = pty.openpty()
        self.resize(40, 17)
        self.process = subprocess.Popen(
            [BIN / "cordiact", "-C", project.ws], env=dict(project.env, TERM="xterm-256color"),
            stdin=slave, stdout=slave, stderr=slave, start_new_session=True)
        os.close(slave)
        self.output = bytearray()

    def resize(self, cols, rows):
        fcntl.ioctl(self.master, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, 0, 0))

    def send(self, text):
        os.write(self.master, text.encode())

    def drain(self, seconds=.25):
        end = time.monotonic() + seconds
        while time.monotonic() < end:
            if select.select([self.master], [], [], .03)[0]:
                try:
                    self.output.extend(os.read(self.master, 65536))
                except OSError:
                    break

    def ready(self, label="就绪"):
        for _ in range(50):
            self.drain(.1)
            if label.encode() in re.sub(rb"\x1b\[[0-9;?]*[A-Za-z]", b"", self.output):
                return
        raise AssertionError(self.output[-500:])

    def close(self):
        if self.process.poll() is None:
            self.send("\x04")
            self.drain()
            try:
                self.process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
        os.close(self.master)


class Pty(unittest.TestCase):
    def test_edit_rejected_plan_without_retyping(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        t = Terminal(p)
        self.addCleanup(t.close)
        t.ready()
        observer = Client(p, observe=True)
        t.send("/set-plan 修复\r")
        t.drain()
        observer.wait(lambda v: v["plan"]["revision"] == "1")
        t.send("/set-plan 修复\r")
        t.ready("计划没有变化")
        t.send("解析\r")
        t.drain()
        observer.wait(lambda v: v["plan"] == {"revision": "2", "text": "修复解析"})
        self.assertEqual([e["kind"] for e in observer.view["events"]], ["plan", "plan"])

    def test_type_while_waiting_for_acknowledgement(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        t = Terminal(p)
        self.addCleanup(t.close)
        t.ready()
        observer = Client(p, observe=True)
        p.daemon.send_signal(signal.SIGSTOP)
        try:
            t.send("/code\r/set-plan 修复\r")
            t.ready("未发送")
        finally:
            p.daemon.send_signal(signal.SIGCONT)
        t.ready("允许提议修改")
        self.assertFalse(observer.snapshot()["events"])
        t.send("解析\r")
        t.ready("修复解析")
        observer.wait(lambda v: v["plan"] == {"revision": "1", "text": "修复解析"})
        self.assertEqual([e["kind"] for e in observer.view["events"]], ["plan"])

    def test_cleared_and_retyped_prefix_is_a_new_draft(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        t = Terminal(p)
        self.addCleanup(t.close)
        t.ready()
        observer = Client(p, observe=True)
        p.daemon.send_signal(signal.SIGSTOP)
        try:
            t.send("/set-plan A\r\x15/set-plan AB\r")  # Ctrl+U before retyping
            t.ready("未发送")
        finally:
            p.daemon.send_signal(signal.SIGCONT)
        t.ready("#1")
        self.assertEqual(observer.snapshot()["plan"]["text"], "A")
        t.send("C\r")
        t.drain()
        observer.wait(lambda v: v["plan"] == {"revision": "2", "text": "ABC"})

    def test_palette_and_local_appearance(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        t = Terminal(p)
        self.addCleanup(t.close)
        t.ready()
        monitor = Client(p, observe=True)
        t.send("\x0b")  # Ctrl+K
        t.ready("查找命令")
        t.send("read\r")
        t.drain(.35)
        self.assertFalse(monitor.snapshot()["events"])
        t.send("parser.py\r")
        t.drain(.5)
        monitor.wait(lambda v: not v["turn"] and any("def records" in e["text"] for e in v["events"]))
        self.assertEqual(monitor.view["events"][0]["text"], "/read parser.py")
        t.send("\x1b[15~")  # F5
        t.ready("任务记录")
        t.send("\x1b")
        t.drain()
        t.send("/set-plan Keep\x0b")
        t.drain()
        t.send("search\r")
        t.ready("已有草稿")
        t.send(" this draft\r")
        t.drain(.45)
        monitor.wait(lambda v: v["plan"]["text"] == "Keep this draft")
        t.send("\x1bOS")  # F4
        t.drain(.4)
        self.assertEqual((p.state / "appearance").read_text().strip(), "dark")
        self.assertIn(b"48;2;24;27;28", t.output)
        t.send("\x04")
        t.drain()
        self.assertEqual(t.process.wait(timeout=3), 0)
        monitor.wait(lambda v: not v["controller"])
        other = Terminal(p)
        self.addCleanup(other.close)
        other.drain(.6)
        self.assertIn(b"48;2;24;27;28", other.output)

    def test_history_stops_at_session_boundary(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        Client(p, session="other").control("set_plan", base="0", text="Other session")
        owner = Client(p)
        owner.control("set_plan", base="0", text="First entry")
        for i in range(1, 101):
            owner.control("set_plan", base=str(i), text=f"Revision {i}")
        view = owner.snapshot()
        self.assertEqual(len(view["events"]), 100)
        older = owner.call("session.history", before=view["events"][0]["seq"])
        self.assertEqual([e["seq"] for e in older], [view["first_event_seq"]])
        self.assertNotEqual(view["first_event_seq"], "1")
        owner.close()
        Client(p, observe=True).wait(lambda v: not v["controller"])
        t = Terminal(p)
        self.addCleanup(t.close)
        t.ready("描述任务")
        t.send("\x1b[15~")  # F5
        t.ready("更早")
        t.output.clear()
        t.send("h")
        t.ready("First entry")
        t.send("h")  # On the first page, this returns instead of requesting an empty page.
        t.ready("描述任务")
        self.assertNotIn("已到达最早记录".encode(), t.output)

    def test_memory_and_live_board_keys(self):
        from collaboration import board, submit
        p = Project()
        self.addCleanup(p.close)
        p.run()
        setup = Client(p)
        submit(setup, "/memory on")
        board(setup, "new 终端核对", "add reader --plan 阅读项目", "task reader /inspect")
        setup.close()
        t = Terminal(p)
        self.addCleanup(t.close)
        monitor = Client(p, observe=True)
        monitor.wait(lambda v: v["controller"] == "tui")
        t.drain(.3)
        t.send("\x1bOR")  # F3
        t.ready("项目记忆")
        t.send("\x1b")
        t.drain(.25)
        t.send("\x1bOQ")  # F2
        t.ready("终端核对")
        t.send("\x1b")
        t.drain(.25)
        t.send("/team run\r")
        t.drain(.35)
        monitor.wait(lambda v: not v["turn"] and v["team"]["tasks"][0]["status"] == "done")
        self.assertIn("parser.py", monitor.view["team"]["tasks"][0]["result"])

    def test_permission_picker_preserves_draft_and_requires_full_confirmation(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        t = Terminal(p)
        self.addCleanup(t.close)
        t.ready()
        monitor = Client(p, observe=True)
        f6 = "\x1b[17~"
        t.send("/set-plan 保留草稿" + f6)
        t.ready("分档权限")
        t.send("3\r")
        t.drain()
        monitor.wait(lambda v: v["settings"]["permissions"] == "workspace")
        t.send("\r")
        t.drain()
        monitor.wait(lambda v: v["plan"]["text"] == "保留草稿")
        t.send(f6 + "5\r")
        t.ready("确认完全访问")
        t.drain(.3)
        t.send("\x1b[200~f\r\x1b[201~")
        t.drain()
        self.assertEqual(monitor.snapshot()["settings"]["permissions"], "workspace")
        t.send("nnnf")
        t.drain()
        monitor.wait(lambda v: v["settings"]["permissions"] == "full")
        t.send(f6 + "4\r")
        t.drain()
        monitor.wait(lambda v: v["settings"]["permissions"] == "review")
        t.send("/run touch unapproved\r")
        t.drain(.5)
        self.assertIn("未设置", monitor.pending()["preview"])
        t.ready("操作审批")
        t.drain(.35)
        t.send("2\r")
        t.drain()
        monitor.ended()
        self.assertFalse((p.ws / "unapproved").exists())

    def test_approval_and_text_input(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        t = Terminal(p)
        self.addCleanup(t.close)
        t.ready()
        a = Client(p, observe=True)
        t.send("/inspect\r")
        t.drain(.45)
        a.wait(lambda v: any("parser.py" in e["text"] for e in v["events"]))
        t.send("中文任务\r")
        t.drain(.35)
        a.wait(lambda v: any(e["text"] == "中文任务" for e in v["events"]))
        t.send("/code\r")
        t.ready("允许提议修改")
        a.wait(lambda v: v["settings"]["mode"] == "code")
        t.send("/run printf once > reviewed\r")
        t.drain(.55)
        pending = a.pending()
        self.assertIn("reviewed", pending["preview"])
        t.send("\x1b[200~1\r\x1b[201~")
        t.drain(.3)
        self.assertEqual(a.pending()["operation"], pending["operation"])
        self.assertFalse((p.ws / "reviewed").exists())
        t.resize(50, 25)
        t.drain()
        t.send("nnn1\r")
        t.drain(.5)
        a.ended()
        self.assertEqual((p.ws / "reviewed").read_text(), "once")
        t.send("\x04")
        t.drain()
        self.assertEqual(t.process.wait(timeout=3), 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
