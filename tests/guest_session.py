"""Run only in the disposable, disconnected VM started by guest_vm.py."""
from pathlib import Path
import json
import os
import subprocess
from install import coding
from parity import BIN
from responses import Api, function, message, sse
from tui import Tty


def check_sandbox():
    with Api(None) as api:
        doctor = json.loads(api.run(BIN, "doctor", "--json").stdout)
        assert doctor["system"] and doctor["agent"] == "typescript"
        assert doctor["sandbox"] == "read-only"
        ro = api.run(BIN, "sandbox", "-P", ":read-only", "--", "touch", "blocked", check=False)
        assert ro.returncode != 0 and not (api.ws / "blocked").exists()
        api.run(BIN, "sandbox", "-P", ":workspace", "--", "touch", "allowed")
        assert (api.ws / "allowed").exists()
        git = api.run(BIN, "sandbox", "-P", ":workspace", "--", "touch", ".git/blocked", check=False)
        assert git.returncode != 0 and not (api.ws / ".git/blocked").exists()
        print("doctor ready, read-only, workspace write, protected Git metadata passed", flush=True)


def check_status():
    def model(_req, n):
        if n == 1:
            call = {**function("android_status", "status"), "namespace": "mcp__cordihost"}
            return sse([call], n)
        assert n == 2
        return sse([message("status-verified")], n)

    with Api(model) as api:
        with (api.codex / "config.toml").open("a") as f:
            f.write('''
[mcp_servers.cordihost]
command = "/usr/local/bin/cordi"
args = ["mcp"]
env_vars = ["CORDI_SOCKET"]
required = true
enabled_tools = ["android_status"]
default_tools_approval_mode = "prompt"
''')
        with Tty(api, "-a", "on-request", "--no-subagents") as tty:
            tty.expect("开始编程对话", 90)
            tty.send("check status\r")
            tty.expect("输入 yes", 90)
            assert b"android_status" in tty.raw
            tty.send("yes\r")
            tty.expect("status-verified", 90)
            output = next(i["output"] for i in api.requests[-1]["input"]
                          if i.get("call_id") == "status" and i["type"] == "function_call_output")
            assert "guestMemoryMiB" in str(output)
            tty.exit()
    print("terminal, manual approval and cordi mcp passed", flush=True)


if __name__ == "__main__":
    if os.environ.get("CORDIACT_DISPOSABLE_VM") != "1":
        raise SystemExit("run through tests/guest_vm.py in a disposable snapshot")
    assert os.getuid() != 0 and os.uname().machine == "aarch64"
    assert Path("/run/user/1000/cordi.sock").is_socket()
    print(subprocess.check_output([BIN, "--version"], text=True).strip(), flush=True)
    check_sandbox()
    print("Running the installed plugin and Python regression test", flush=True)
    coding(BIN, (Path.home() / ".local/opt/cordiact/current").resolve(), timeout=300, yield_ms=100)
    print("Waiting for the cordi MCP prompt in the terminal", flush=True)
    check_status()
