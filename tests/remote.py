"""Local transports and two-way interoperability against the pinned release."""
import contextlib
import hashlib
import http.client
import json
from pathlib import Path
import secrets
import select
import socket
import subprocess
import time
import unittest

from parity import BIN, REFERENCE
from responses import Api, message, sse, function


def tcp():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return "ws://127.0.0.1:" + str(sock.getsockname()[1])


@contextlib.contextmanager
def listener(api, binary, endpoint, *flags):
    p = subprocess.Popen([binary, "--disable", "plugins", "app-server", "--listen", endpoint, *flags],
                         cwd=api.ws, env=api.env, stdin=subprocess.DEVNULL,
                         stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        timeout = time.monotonic() + 20
        while p.poll() is None and time.monotonic() < timeout:
            if endpoint.startswith("unix:"):
                if Path(endpoint[7:]).exists():
                    break
            else:
                try:
                    with socket.create_connection(("127.0.0.1", int(endpoint.rsplit(":", 1)[1])), .1):
                        break
                except OSError:
                    pass
            time.sleep(.03)
        else:
            if p.poll() is None:
                raise AssertionError("server readiness timed out")
            raise AssertionError(p.stderr.read()[-600:])
        yield p
    finally:
        if p.poll() is None:
            p.terminate()
        try:
            p.communicate(timeout=6)
        except subprocess.TimeoutExpired:
            p.kill()
            p.communicate()
            raise


def invoke(api, binary, *args, check=True, data=""):
    # Remote exec rejects config overrides. Disable the marketplace on the server.
    p = subprocess.run([binary, *args], cwd=api.ws, env=api.env, text=True, input=data,
                       capture_output=True, timeout=30)
    if check and p.returncode:
        raise AssertionError((p.returncode, p.stdout[-400:], p.stderr[-500:]))
    return p


def dialogue(client, server, unix):
    def respond(_, n):
        if n == 1:
            return sse([message("checking", "commentary", "partial"),
                        function("exec_command", "call123", cmd="printf remote-check")], n)
        return sse([message("reply " + str(n), item="reply" + str(n))], n)

    with Api(respond) as api:
        endpoint = "unix://" + str(api.tmp / "rpc.sock") if unix else tcp()
        with listener(api, server, endpoint):
            def turn(*args):
                result = invoke(api, client, "exec", "--remote", endpoint, "--json", *args)
                return [json.loads(row) for row in result.stdout.splitlines()]

            first = turn("--effort", "low", "hello")
            thread = first[0].pop("thread_id")
            dest = api.tmp / "answer"
            second = turn("resume", thread, "-o", str(dest), "again")
            assert second[0].pop("thread_id") == thread
            assert dest.read_text().strip() == "reply 3"
            assert "remote-check" in json.dumps(api.requests[1]["input"])
            assert "hello" in json.dumps(api.requests[2]["input"])
            assert len(api.requests) == 3
            return first, second, api.requests[0]["reasoning"]


class Transports(unittest.TestCase):
    def test_interop(self):
        expected = dialogue(REFERENCE, REFERENCE, False)
        for client, server in [(BIN, REFERENCE), (REFERENCE, BIN), (BIN, BIN)]:
            for unix in [False, True]:
                with self.subTest(client=client.name, server=server.name, unix=unix):
                    self.assertEqual(dialogue(client, server, unix), expected)

    def test_http_and_unsupported_settings(self):
        with Api(None) as api:
            endpoint = tcp()
            with listener(api, BIN, endpoint):
                for path, headers, status in [("healthz", {}, 200), ("readyz", {}, 200),
                        ("healthz", {"Origin": "http://example.invalid"}, 403),
                        ("rpc", {"Origin": "http://example.invalid", "Connection": "Upgrade",
                                 "Upgrade": "websocket"}, 403)]:
                    conn = http.client.HTTPConnection(endpoint[5:], timeout=3)
                    conn.request("GET", "/" + path, headers=headers)
                    response = conn.getresponse()
                    self.assertEqual(response.status, status)
                    self.assertEqual(response.read(), b"")
                    conn.close()
                for binary in (BIN, REFERENCE):
                    for bad in [("-s", "read-only"), ("--ephemeral",), ("--trust",),
                                ("-c", "features.plugins=false"), ("resume", "--last")]:
                        r = invoke(api, binary, "exec", "--remote", endpoint, *bad, "text", check=False)
                        self.assertNotEqual(r.returncode, 0)
            self.assertEqual(api.requests, [])

    def test_unix_proxy(self):
        with Api(None) as api:
            path = api.tmp / ("long directory " * 8) / "space # socket"
            endpoint = "unix://" + str(path)
            with listener(api, BIN, endpoint):
                self.assertTrue(path.is_symlink())
                self.assertTrue(path.resolve().is_socket())
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
                for binary in (REFERENCE,BIN):
                    p = subprocess.Popen([binary, "app-server", "proxy", "--sock", path],
                                         cwd=api.ws, env=api.env, stdin=subprocess.PIPE,
                                         stdout=subprocess.PIPE, stderr=subprocess.PIPE)
                    try:
                        p.stdin.write(b"GET /rpc HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\n"
                                      b"Connection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                                      b"Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                        p.stdin.flush()
                        self.assertTrue(select.select([p.stdout], [], [], 10)[0])
                        self.assertIn(b"101",p.stdout.readline())
                        headers = b""
                        while True:
                            line=p.stdout.readline()
                            if not line or line==b"\r\n":
                                break
                            headers+=line
                        self.assertIn(b"s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", headers)
                        p.stdin.write(b"\x88\x80\x00\x00\x00\x00")
                        p.stdin.flush()
                        self.assertEqual(p.stdout.read(2),b"\x88\x00")
                    finally:
                        p.communicate(timeout=8)
            self.assertFalse(path.is_symlink())
            path.write_text("preserve")
            self.assertNotEqual(invoke(api, BIN, "app-server", "--listen", endpoint, check=False).returncode, 0)
            self.assertEqual(path.read_text(), "preserve")

    def test_capability_token(self):
        with Api(lambda _, n: sse([message("ok")], n)) as api:
            endpoint = tcp()
            secret = secrets.token_urlsafe(32)
            token = api.tmp / "capability"
            token.write_text(secret)
            token.chmod(0o600)
            digest = hashlib.sha256(secret.encode()).hexdigest()
            for flags in [("--ws-token-sha256", digest), ("--ws-token-file", str(token))]:
                with listener(api, BIN, endpoint, "--ws-auth", "capability-token", *flags):
                    api.env["APP_ACCESS"] = "wrong"
                    args = ("exec", "--remote", endpoint, "--remote-auth-token-env", "APP_ACCESS", "test")
                    p = invoke(api, BIN, *args, check=False)
                    self.assertNotEqual(p.returncode, 0)
                    self.assertIn("401", p.stderr)
                    api.env["APP_ACCESS"] = secret
                    for binary in (BIN, REFERENCE):
                        p = invoke(api, binary, *args)
                        self.assertNotIn(secret, p.stdout + p.stderr)
                        self.assertIn("ok", p.stdout)
            self.assertEqual(len(api.requests), 4)
            self.assertNotIn(secret, json.dumps([api.headers, api.requests]))


if __name__ == "__main__":
    unittest.main(verbosity=2)
