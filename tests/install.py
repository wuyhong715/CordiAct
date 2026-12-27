"""Offline smoke test for a clean Linux prefix and a corrupt volume."""
from pathlib import Path
import json
import os
import platform
import shutil
import subprocess
import sys
import tempfile

from responses import Api, message, sse, system_path


ROOT = Path(__file__).resolve().parents[1]
VOLUMES = ROOT / "artifacts" / ("linux-" + platform.machine())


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
        assert manifest["codex"] == "0.180.0"
        assert all(Path(path).name not in {"codex","codex-code-mode-host","codex-exec-server","codex-app-server"}
                   for path in manifest["files"])
        assert (current/"share/licenses/codex/NOTICE").exists()
        assert (current/"lib/cordiact/codex-resources/bwrap").is_file()
        # The client must work with no Node, npm, external Codex, or development overrides on PATH.
        api.env.update(PATH=system_path(), NODE_OPTIONS="--require=missing.cjs")
        binary=prefix/"bin/cordiact"
        assert "0.180.0" in api.run(binary, "--version").stdout
        p=api.run(binary, "exec", "--json", "--ephemeral", "-m", "gpt-6.3-astra", "installed")
        assert "installed" in p.stdout and "turn.completed" in p.stdout
        assert json.loads(api.run(binary,"doctor","--json").stdout)["system"]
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
