"""Installed port -> unmodified CordiHost C client -> fake Android Unix peer.

Use only a temporary socket. No phone, application permissions or real user data.
The frame and tool definitions follow CordiHost 327a9223 AgentProtocol.kt.
"""
import json
import os
from pathlib import Path
import socketserver
import struct
import threading
import unittest

from mcp import receipt
from parity import BIN
from responses import Api, function, message, sse
from tui import Tty

COMMANDS = {
    "status": (), "dirs": (), "ls": ("remote", "after"), "read": ("remote",),
    "write": ("remote", "text"), "mkdir": ("remote",), "pull": ("remote", "local"),
    "push": ("local", "remote"), "open": ("local",), "share": ("local",),
    "send": ("text",), "url": ("url",), "preview": ("port",),
}


def tools():
    for name, keys in COMMANDS.items():
        fields = {k: {"type": "integer" if k == "port" else "string"} for k in keys}
        yield {"name": "android_" + name, "description": "Fixture for " + name,
               "inputSchema": {"type": "object", "properties": fields, "additionalProperties": False,
                               "required": list(keys[:-1] if name in ("ls", "pull") else keys)}}


class Android(socketserver.StreamRequestHandler):
    def handle(self):
        count, = struct.unpack("!I", self.rfile.read(4))
        assert 1 < count <= 65536
        data = self.rfile.read(count)
        assert data[:1] == b"J"
        req = json.loads(data[1:])
        assert req["jsonrpc"] == "2.0"
        self.server.requests.append(req)
        body = self.reply(req)
        self.wfile.write(struct.pack("!I", len(body)) + body)

    def reply(self, req):
        method = req["method"]
        if "id" not in req:
            return b"\x02"
        if method == "initialize":
            assert req["params"]["protocolVersion"] == "2025-06-18"
            result = {"protocolVersion": "2025-06-18", "capabilities": {"tools": {"listChanged": False}},
                      "serverInfo": {"name": "cordihost", "version": "0.4.0"}}
        elif method == "tools/list":
            result = {"tools": list(tools())}
        elif method == "tools/call":
            args = req["params"]
            self.server.calls.append(args)
            assert args["name"] == "android_status" and args.get("arguments") == {}
            item = json.dumps({"agentEnabled": False, "guestMemoryMiB": getattr(self.server, "memory", 1536),
                               "share": "~/Share"})
            result = {"content": [{"type": "text", "text": item}], "isError": False}
        else:
            return b"\0" + json.dumps({"jsonrpc": "2.0", "id": req["id"],
                                       "error": {"code": -32601, "message": "Method not found"}}).encode()
        return b"\0" + json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": result}).encode()


def model(_request, n):
    if n == 1:
        return sse([dict(type="tool_search_call", execution="client",
                         arguments={"query": "android_status", "limit": 8},
                         id="tsc_1", call_id="find", status="completed")], n)
    if n in (2, 4, 6):
        name = "android_status" if n < 6 else "android_dirs"
        return sse([{**function(name, "call" + str(n)), "namespace": "mcp__cordihost"}], n)
    return sse([message("finished-" + str(n))], n)


class GuestBridge(unittest.TestCase):
    def test_cordi_mcp_with_prompt_and_allowlist(self):
        client = Path(os.environ["CORDIACT_TEST_CORDI"])
        self.assertTrue(client.is_absolute() and client.is_file())
        self.assertFalse(Path("/run/user/1000/cordi.sock").exists())
        with Api(model) as api:
            address = str(api.tmp / "cordi.sock")
            with socketserver.UnixStreamServer(address, Android) as server:
                server.requests, server.calls = [], []
                api.env["CORDI_SOCKET"] = address
                threading.Thread(target=server.serve_forever, args=(0.05,), daemon=True).start()
                try:
                    api.run(BIN, "mcp", "add", "cordihost", "--", str(client), "mcp")
                    self.assertIn("cordihost", api.run(BIN, "mcp", "list").stdout)
                    self.assertIn("stdio", api.run(BIN, "mcp", "get", "cordihost").stdout)
                    self.assertFalse(server.requests)
                    with (api.codex / "config.toml").open("a") as f:
                        f.write('\nenv_vars = ["CORDI_SOCKET"]\nenabled_tools = ["android_status"]\n'
                                'default_tools_approval_mode = "prompt"\nrequired = true\n')
                    with Tty(api, "-a", "on-request", "--no-subagents") as ui:
                        ui.expect("开始编程对话")
                        ui.send("status\r")
                        ui.expect("输入 yes")
                        self.assertIn(b"android_status", ui.raw)
                        offered = receipt(api, "find")["tools"]
                        self.assertEqual([t["name"] for group in offered for t in group["tools"]
                                          if t["name"].startswith("android_")], ["android_status"])
                        self.assertFalse(server.calls)
                        ui.send("\r")
                        ui.expect("finished-3")
                        self.assertIn("rejected", str(receipt(api, "call2")))
                        self.assertFalse(server.calls)
                        ui.send("status again\r")
                        ui.expect("输入 yes")
                        ui.send("yes\r")
                        ui.expect("finished-5")
                        self.assertIn("guestMemoryMiB", str(receipt(api, "call4")))
                        ui.send("dirs\r")
                        ui.expect("finished-7")
                        self.assertIn("unsupported", str(receipt(api, "call6")))
                        self.assertEqual([call["name"] for call in server.calls], ["android_status"])
                        self.assertNotIn(address, json.dumps(api.requests))
                        ui.exit()
                    api.run(BIN, "mcp", "remove", "cordihost")
                    self.assertEqual(json.loads(api.run(BIN, "mcp", "list", "--json").stdout), [])
                finally:
                    server.shutdown()


if __name__ == "__main__":
    unittest.main(verbosity=2)
