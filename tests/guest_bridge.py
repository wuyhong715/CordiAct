"""Exercise the real upstream cordi C client in a disposable Debian container.

The peer behind its Unix socket is a local fixture for the Android bridge.
No phone, device data or credentials are involved. Never bind a real guest socket.
"""
import json
from pathlib import Path
import socketserver
import struct
import threading
import unittest

from sessions import Client, Project, RpcError

ADDRESS = "/run/user/1000/cordi.sock"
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


class AndroidFixture(socketserver.StreamRequestHandler):
    def handle(self):
        count, = struct.unpack("!I", self.rfile.read(4))
        assert 1 < count <= 65536
        data = self.rfile.read(count)
        assert data[:1] == b"J"
        req = json.loads(data[1:])
        assert req["jsonrpc"] == "2.0"
        body = self.reply(req)
        self.wfile.write(struct.pack("!I", len(body)) + body)

    def reply(self, req):
        method = req["method"]
        if method == "notifications/initialized":
            assert "id" not in req
            return b"\x02"
        if method == "initialize":
            assert req["params"]["protocolVersion"] == "2025-11-25"
            result = {"protocolVersion": "2025-11-25", "capabilities": {"tools": {"listChanged": False}},
                      "serverInfo": {"name": "cordihost", "version": "0.2.0"}}
        elif method == "tools/list":
            result = {"tools": list(tools())}
        else:
            assert method == "tools/call"
            params = req["params"]
            self.server.calls.append(params)
            if params["name"] == "android_status":
                item = json.dumps({"agentEnabled": False, "guestMemoryMiB": 1536, "share": "~/Share"})
                error = False
            else:
                item, error = "请在 CordiHost 中开启本次会话的访问权限", True
            result = {"content": [{"type": "text", "text": item}], "isError": error}
        return b"\0" + json.dumps({"jsonrpc": "2.0", "id": req["id"], "result": result}).encode()


class Bridge(unittest.TestCase):
    def test_bundled_agent_to_upstream_cordi_and_android_fixture(self):
        self.assertTrue(Path("/.dockerenv").exists())
        self.assertFalse(Path(ADDRESS).exists())
        server = socketserver.UnixStreamServer(ADDRESS, AndroidFixture)
        self.addCleanup(Path(ADDRESS).unlink)
        self.addCleanup(server.server_close)
        server.calls = []
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.shutdown)
        p = Project()
        self.addCleanup(p.close)
        p.run()
        tui, gui = Client(p, "tui"), Client(p, "gui")
        options = {"program": "/usr/local/bin/cordi", "args": ["mcp"]}
        with self.assertRaises(RpcError):
            tui.control("mcp", trust=True, **options)
        tui.control("mode", mode="code")
        with self.assertRaises(RpcError):
            tui.control("mcp", trust=False, **options)
        tui.control("mcp", trust=True, **options)
        self.assertEqual(set(gui.snapshot()["mcp"]), {"android_" + k for k in COMMANDS})
        tui.start("", "phone")
        self.assertIn("/phone status", tui.ended()["text"])
        self.assertEqual(server.calls, [])
        tui.start("status", "phone")
        self.assertIn("android_status", tui.pending()["preview"])
        gui.takeover()
        gui.decide()
        self.assertIn("guestMemoryMiB", gui.ended()["text"])
        self.assertEqual(server.calls, [{"name": "android_status", "arguments": {}}])
        gui.start('ls {"remote":"d1"}', "phone")
        self.assertIn('"d1"', gui.pending()["preview"])
        gui.decide(False)
        gui.ended()
        self.assertEqual(len(server.calls), 1)
        gui.start("dirs", "phone")
        gui.pending()
        gui.decide()
        self.assertIn("开启本次会话", gui.ended()["text"])
        self.assertEqual(len(server.calls), 2)
        gui.control("mode", mode="plan")
        self.assertEqual(tui.snapshot()["mcp"], [])
        gui.start("status", "phone")
        self.assertIn("/cordihost", gui.ended()["text"])
        self.assertEqual(len(server.calls), 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
