"""Exercise the exact volumes uploaded to Actions, with no system Node on PATH."""
from hashlib import sha256
from pathlib import Path
import io
import json
import os
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile
import unittest

ARTIFACT = Path(__file__).resolve().parents[1] / "artifacts" / ("linux-" + platform.machine())


def broken_upgrade(directory):
    """Hashes are valid, but the new host cannot start the bundled Agent."""
    directory.mkdir()
    shutil.copyfile(ARTIFACT / "install.py", directory / "install.py")
    manifest = json.loads((ARTIFACT / "manifest.json").read_text())
    files = {name: b"" for name in (
        "lib/cordiact/agent.mjs", "lib/cordiact/catalog.json", "share/cordiact.svg",
        "share/cordiact.desktop", "LICENSE")}
    for name in ("cordiact", "cordiactd", "cordiact-gui"):
        files["bin/" + name] = (
            f'#!/bin/sh\nif [ "$1" = "--probe" ]; then echo probe-failed >&2; exit 1; fi\n'
            f'echo {name} {manifest["version"]}\n').encode()
    files["lib/cordiact/node"] = f'#!/bin/sh\necho {manifest["node"]}\n'.encode()
    part = directory / f'cordiact-{manifest["machine"]}.tar.xz.part00'
    with tarfile.open(part, "w:xz") as tar:
        for name, data in files.items():
            info = tarfile.TarInfo(name)
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
    digest = sha256(part.read_bytes()).hexdigest()
    size = part.stat().st_size
    manifest.update(sha256=digest, bytes=size, parts=[dict(name=part.name, bytes=size, sha256=digest)],
                    files={k: sha256(v).hexdigest() for k, v in files.items()})
    (directory / "manifest.json").write_text(json.dumps(manifest))


class Offline(unittest.TestCase):
    def test_failed_handshake_preserves_previous_version(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            prefix = root / "prefix"
            current = prefix / "opt/cordiact/current"
            previous = current.parent / "linux-0000000000000000"
            previous.mkdir(parents=True)
            (previous / ".installed-by-cordiact").write_text("previous")
            current.symlink_to(previous)
            entry = prefix / "bin/cordiact"
            entry.parent.mkdir()
            entry.symlink_to(current / "bin/cordiact")
            package = root / "candidate"
            broken_upgrade(package)
            command = [sys.executable, package / "install.py", "--prefix", prefix]
            subprocess.run(command + ["--check"], check=True)
            self.assertNotEqual(subprocess.run(command + ["--check", "--remove"],
                                              capture_output=True).returncode, 0)
            result = subprocess.run(command, capture_output=True, text=True, timeout=20)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("probe-failed", result.stderr)
            self.assertIn("未切换安装版本", result.stderr)
            self.assertEqual(current.readlink(), previous)
            self.assertEqual(entry.readlink(), current / "bin/cordiact")
            self.assertEqual(set(current.parent.iterdir()), {previous, current})
            self.assertEqual((previous / ".installed-by-cordiact").read_text(), "previous")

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
            release = prefix / "opt/cordiact/current"
            notices = release / "share/licenses"
            dependencies = json.loads((notices / "dependencies.json").read_text())
            versions = {d["name"]: d["version"] for d in dependencies}
            for name, lib in (("libxkbcommon0", "libxkbcommon.so.0"),
                              ("libxkbcommon-x11-0", "libxkbcommon-x11.so.0"),
                              ("libxcb-xkb1", "libxcb-xkb.so.1")):
                self.assertTrue(versions[name])
                self.assertTrue((notices / "debian" / (name + ".txt")).is_file())
                binary = (release / "lib/cordiact/x11" / lib).read_bytes()
                self.assertEqual(binary[:4], b"\x7fELF")
                self.assertEqual(int.from_bytes(binary[18:20], "little"),
                                 {"aarch64": 183, "x86_64": 62}[platform.machine()])
            state = root / "home"
            env = dict(HOME=str(root), CORDIACT_HOME=str(state), PATH=str(root / "empty"), LANG="C.UTF-8")
            workspace = root / "sample"
            workspace.mkdir()
            (workspace / "README.md").write_text("local project")
            report = subprocess.check_output(
                [prefix / "bin/cordiact", "doctor", "--json"], text=True, timeout=20, env=dict(
                    env, CORDIACT_API_KEY="never-echo", CORDIACT_API_BASE="invalid://sensitive"
                ))
            self.assertNotIn("never-echo", report)
            self.assertNotIn("sensitive", report)
            diagnostic = json.loads(report)
            self.assertTrue(diagnostic["ok"])
            self.assertEqual(diagnostic["agent"]["node_major"], 26)
            self.assertGreater(diagnostic["agent"]["plugins"], 0)
            self.assertFalse(diagnostic["x11"])
            self.assertEqual(diagnostic["arch"], platform.machine())
            self.assertFalse(state.exists())
            no_display = subprocess.run([prefix / "bin/cordiact-gui"], text=True, timeout=8,
                                       env=dict(env, DISPLAY=":59593"), capture_output=True)
            self.assertNotEqual(no_display.returncode, 0)
            self.assertIn("无法连接 X11", no_display.stderr)
            self.assertNotIn("panicked", no_display.stderr)
            self.assertFalse(state.exists())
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
