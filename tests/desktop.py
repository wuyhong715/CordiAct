"""Check first launch inside an Xvfb display managed by IceWM."""
import os
from pathlib import Path
import re
import subprocess
import time
import unittest

from native import Window
from screen import capture
from sessions import Client, Project


def geometry(window):
    info = subprocess.check_output(["xwininfo", "-id", window], text=True, timeout=5)
    return tuple(int(re.search(label + r":\s*(-?[0-9]+)", info)[1])
                 for label in ("Absolute upper-left X", "Absolute upper-left Y", "Width", "Height"))


def workarea(wm):
    for _ in range(100):
        if wm.poll() is not None:
            raise RuntimeError("IceWM exited before publishing the work area")
        prop = subprocess.check_output(["xprop", "-root", "_NET_WORKAREA"], text=True, timeout=5)
        if "=" in prop:
            values = list(map(int, re.findall(r"[0-9]+", prop.split("=", 1)[1])))
            if len(values) >= 4 and values[3] < 640:
                return tuple(values[:4])
        time.sleep(.05)
    raise AssertionError("Expected a 1024x640 display with a visible IceWM taskbar")


class ManagedDesktop(unittest.TestCase):
    def test_operation_buttons_above_panel(self):
        p = Project()
        self.addCleanup(p.close)
        conf = p.root / "icewm"
        conf.mkdir()
        (conf / "preferences").write_text(
            "ShowTaskBar=1\nTaskBarAtTop=0\nTaskBarAutoHide=0\nTaskBarShowCPUStatus=0\n")
        theme = conf / "themes" / "small"
        theme.mkdir(parents=True)
        (theme / "default.theme").write_text("Look=flat\nTitleBarHeight=31\n")
        (conf / "theme").write_text('Theme="small/default.theme"\n')
        wm = subprocess.Popen(["icewm"], env=dict(p.env, ICEWM_PRIVCFG=str(conf), HOME=str(p.root)))

        def stop():
            if wm.poll() is None:
                wm.terminate()
            wm.wait(timeout=8)

        self.addCleanup(stop)
        left, top, width, height = workarea(wm)
        self.assertEqual((left, top, width), (0, 0, 1024))
        p.run()
        gui = Window(p)
        self.addCleanup(gui.close)
        observer = Client(p, observe=True)
        observer.wait(lambda v: v["controller"] == "gui")
        gui.submit("/code")
        observer.wait(lambda v: v["settings"]["mode"] == "code")
        gui.submit("/run printf checked")
        gate = observer.pending()
        self.assertIn("printf checked", gate["preview"])
        time.sleep(1.3)
        shots = Path(os.environ.get("CORDIACT_SHOTS", "artifacts/screens"))
        shots.mkdir(parents=True, exist_ok=True)
        capture(shots / "icewm-approval.png")
        x, y, w, h = geometry(gui.id)
        print(f"IceWM work area {width}x{height}, client {w}x{h} at ({x}, {y})")
        self.assertGreaterEqual(x, left)
        self.assertGreaterEqual(y, top)
        self.assertLessEqual(x + w, left + width)
        self.assertLessEqual(y + h, top + height)
        gui.click(w - 65, h - 36)
        self.assertEqual(observer.ended()["text"], "退出码 0  ·  workspace-write\nchecked")


if __name__ == "__main__":
    unittest.main(verbosity=2)
