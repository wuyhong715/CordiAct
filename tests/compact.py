"""The first frame on small X11 desktops must not depend on a resize event."""
import os
from pathlib import Path
import unittest

from native import Window, x
from screen import capture
from sessions import Client, Project


class CompactPermissions(unittest.TestCase):
    def test_first_frame_and_minimum_width(self):
        p = Project()
        self.addCleanup(p.close)
        p.run()
        gui = Window(p)
        self.addCleanup(gui.close)
        monitor = Client(p, observe=True)
        monitor.wait(lambda v: v["controller"] == "gui")
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens")) / "permissions"
        shots.mkdir(parents=True, exist_ok=True)
        gui.wait_pixel(585, 327, 0x0B7257)
        capture(shots / "compact-chat.png")
        gui.click(85, 321)
        gui.wait_pixel(280, 144, 0xDFF2E8)
        capture(shots / "compact-permissions.png")
        gui.click(219, 288)
        monitor.wait(lambda v: v["settings"]["permissions"] == "workspace")
        x("key", "Escape")
        gui.wait_pixel(585, 327, 0x0B7257)
        x("windowsize", gui.id, 534, 380)
        gui.wait_pixel(496, 245, 0x0B7257)
        x("key", "F6")
        gui.wait_pixel(280, 272, 0xDFF2E8)
        capture(shots / "minimum-permissions.png")
        gui.click(210, 150)
        monitor.wait(lambda v: v["settings"]["permissions"] == "read-only")
        self.assertFalse(monitor.view["events"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
