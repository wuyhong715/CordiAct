"""Exercise the exact volumes uploaded to Actions, with no system Node on PATH."""
from pathlib import Path
import json
import os
import platform
import shutil
import subprocess
import sys
import tempfile
import unittest

ARTIFACT = Path(__file__).resolve().parents[1] / "artifacts" / ("linux-" + platform.machine())


class Offline(unittest.TestCase):
    def test_install_update_and_remove(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            prefix = root / "agent install"
            package = root / "volumes"
            shutil.copytree(ARTIFACT, package)
            command = [sys.executable, str(package / "install.py"), "--prefix", str(prefix)]
            subprocess.run(["sha256sum", "--check", "SHA256SUMS"], cwd=package, check=True)
            manifest = json.loads((package / "manifest.json").read_text())
            self.assertTrue(all(p["bytes"] <= 32 * 1024**2 for p in manifest["parts"]))
            part = package / manifest["parts"][-1]["name"]
            part.rename(package / "missing")
            self.assertNotEqual(subprocess.run(command).returncode, 0)
            self.assertFalse((prefix / "bin/cordiact").exists())
            (package / "missing").rename(part)
            subprocess.run(command, check=True)
            subprocess.run(command, check=True)
            desktop = prefix / "share/applications/cordiact.desktop"
            self.assertIn(str(prefix), desktop.read_text())
            state = root / "home"
            env = dict(HOME=str(root), CORDIACT_HOME=str(state), PATH=str(root / "empty"), LANG="C.UTF-8")
            workspace = root / "sample"
            workspace.mkdir()
            (workspace / "README.md").write_text("local project")
            daemon = subprocess.Popen([prefix / "bin/cordiactd", "--idle-seconds", "4"], env=env)
            try:
                import time
                for _ in range(100):
                    if (state / "runtime.sock").exists():
                        break
                    time.sleep(.05)
                result = subprocess.check_output([
                    prefix / "bin/cordiact", "-C", workspace, "ask", "/inspect"
                ], env=env, text=True, timeout=20)
                self.assertIn("README.md", result)
            finally:
                daemon.terminate()
                daemon.wait(timeout=10)
            subprocess.run(command + ["--remove"], check=True)
            self.assertFalse((prefix / "bin/cordiact").exists())
            self.assertFalse(desktop.exists())
            self.assertTrue((state / "sessions.sqlite3").is_file())
            self.assertEqual((workspace / "README.md").read_text(), "local project")


if __name__ == "__main__":
    unittest.main(verbosity=2)
