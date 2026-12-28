"""Offline smoke test for a clean Linux prefix and a corrupt volume."""
from pathlib import Path
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile

from responses import Api, function, message, patch, sse, system_path


ROOT = Path(__file__).resolve().parents[1]
VOLUMES = ROOT / "artifacts" / ("linux-" + platform.machine())


def coding(binary, installed, packaged=True, *, timeout=65, yield_ms=10000):
    """Run the installed TS plugin, fix a real fixture, execute its tests, then resume."""
    issue = r"""*** Begin Patch
*** Update File: test_parser.py
@@
     def test_existing(self):
         self.assertEqual(records("first\nsecond"), ["first", "second"])
+
+    def test_blanks(self):
+        self.assertEqual(records("one\n  \n\n two"), ["one", " two"])
*** End Patch"""
    fix = """*** Begin Patch
*** Update File: parser.py
@@
-    return source.splitlines()
+    return [line for line in source.splitlines() if line.strip()]
*** End Patch"""
    check = "python3 -B -m unittest -v test_parser"
    polls = 0

    def model(req, n):
        nonlocal polls
        outputs = {i["call_id"]: i["output"] for i in req["input"] if i["type"].endswith("_call_output")}
        # Under software emulation even a tiny Python suite can yield early.
        # Read the remaining chunks using the model's normal terminal tool.
        for name in ("before", "after"):
            if name not in outputs:
                continue
            chunks = [v for k, v in outputs.items() if k == name or k.startswith(name + "-poll-")]
            running = re.search(r"^Process running with session ID (\d+)$", chunks[-1], re.M)
            if running:
                assert polls < 8, "test subprocess did not exit"
                polls += 1
                call = function("write_stdin", f"{name}-poll-{polls}", session_id=int(running[1]),
                                chars="", yield_time_ms=30000)
                return sse([call], n)
            code = 1 if name == "before" else 0
            assert f"Process exited with code {code}\n" in chunks[-1], chunks[-1]
            outputs[name] = "".join(chunk.split("\nOutput:\n", 1)[1] for chunk in chunks)
        phase = n - polls
        if phase == 1:
            assert any(i.get("name") == "fixture_length" for i in req["tools"])
            items = [function("fixture_length", "size", text="任务🦀"), patch(issue, "add-test")]
        elif phase == 2:
            assert json.loads(outputs["size"]) == {"length": 3}
            assert "M test_parser.py" in outputs["add-test"], outputs["add-test"]
            items = [function("exec_command", "before", cmd=check, yield_time_ms=yield_ms)]
        elif phase == 3:
            assert "FAILED (failures=1)" in outputs["before"], outputs["before"]
            items = [patch(fix, "fix")]
        elif phase == 4:
            assert "M parser.py" in outputs["fix"], outputs["fix"]
            items = [function("exec_command", "after", cmd=check, yield_time_ms=yield_ms)]
        elif phase == 5:
            assert "Ran 2 tests" in outputs["after"] and "OK" in outputs["after"], outputs["after"]
            items = [message("blank lines fixed", item="answer")]
        elif phase == 6:
            assert "blank lines fixed" in str(req["input"])
            assert "FAILED (failures=1)" in outputs["before"] and "OK" in outputs["after"]
            items = [message("resume verified", item="resumed")]
        else:
            raise AssertionError("unexpected extra request")
        return sse(items, n)

    with Api(model) as api:
        if packaged:
            api.env.update(PATH=system_path(), NODE_OPTIONS="--require=missing.cjs")
        for name in ("parser.py", "test_parser.py"):
            shutil.copyfile(installed / "examples/blank-lines" / name, api.ws / name)
        plugin = installed / "examples/plugin/length.ts"
        response = api.run(binary, "exec", "--json", "-s", "workspace-write", "--plugin", str(plugin),
                           "-o", "out.txt", "Skip blank lines without stripping retained records", timeout=timeout)
        events = [json.loads(line) for line in response.stdout.splitlines()]
        assert events[0]["type"] == "thread.started" and events[-1]["type"] == "turn.completed"
        assert (api.ws / "out.txt").read_text().strip() == "blank lines fixed"
        assert "if line.strip()" in (api.ws / "parser.py").read_text()
        resumed = api.run(binary, "exec", "resume", events[0]["thread_id"], "report verification", timeout=timeout)
        assert resumed.stdout.strip() == "resume verified"
        assert len(api.requests) == 6 + polls
    print("offline plugin, red/green coding turn and cold resume passed")


def main():
    with tempfile.TemporaryDirectory() as tmp, Api(lambda r,n:sse([message("installed")],n)) as api:
        prefix = Path(tmp) / "install with spaces"
        env = {"PATH":"/usr/bin:/bin","HOME":str(api.home),"LANG":"C.UTF-8"}
        def install(*flags, cwd=VOLUMES, success=True):
            proc = subprocess.run([sys.executable, "install.py", "--prefix", prefix, *flags], cwd=cwd,
                                  capture_output=True, env=env, text=True, timeout=120)
            assert (proc.returncode == 0) == success, proc.stderr[-1000:]
        install("--check")
        assert not prefix.exists()
        install()
        current = (prefix/"opt/cordiact/current").resolve()
        manifest = json.loads((VOLUMES/"manifest.json").read_text())
        assert manifest["codex"] == "0.181.0-alpha.32"
        assert all(Path(path).name not in {"codex","codex-code-mode-host","codex-exec-server","codex-app-server"}
                   for path in manifest["files"])
        assert (current/"share/licenses/codex/NOTICE").exists()
        assert (current/"lib/cordiact/codex-resources/bwrap").is_file()
        # The client must work with no Node, npm, external Codex, or development overrides on PATH.
        api.env.update(PATH=system_path(), NODE_OPTIONS="--require=missing.cjs")
        binary=prefix/"bin/cordiact"
        assert "0.181.0-alpha.32" in api.run(binary, "--version").stdout
        p=api.run(binary, "exec", "--json", "--ephemeral", "-m", "gpt-6.3-astra", "installed")
        assert "installed" in p.stdout and "turn.completed" in p.stdout
        assert json.loads(api.run(binary,"doctor","--json").stdout)["system"]
        coding(binary, current)
        wrong = Path(tmp)/"broken"
        wrong.mkdir()
        for f in ["install.py","manifest.json"]:
            shutil.copyfile(VOLUMES/f,wrong/f)
        (wrong/manifest["parts"][0]["name"]).write_bytes(b"bad")
        install(cwd=wrong,success=False)
        assert binary.exists()
        install("--remove")
        assert not binary.is_symlink()
        assert (api.codex/"config.toml").exists()
    print("offline installation passed")


if __name__ == "__main__":
    main()
