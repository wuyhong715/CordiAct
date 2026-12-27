"""MCP authorization with a disposable loopback issuer, no browser or credentials."""
import base64
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import select
import subprocess
import threading
import time
import unittest
from urllib.parse import parse_qs, urlsplit, urlencode
from urllib.request import urlopen

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api


class Issuer(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send_json(self, obj):
        body = json.dumps(obj).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        base = self.server.origin
        if self.path in ("/.well-known/oauth-authorization-server/mcp",
                         "/.well-known/oauth-authorization-server"):
            self.send_json(dict(issuer=base + "/mcp", authorization_endpoint=base + "/authorize",
                                registration_endpoint=base + "/register", token_endpoint=base + "/token",
                                scopes_supported=["read", "offline_access"],
                                code_challenge_methods_supported=["S256"]))
        else:
            self.send_error(404)

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        if self.path == "/token":
            args = parse_qs(body.decode())
            self.server.grants.append(args)
            self.send_json(dict(access_token="ephemeral-token-for-test", token_type="Bearer",
                                expires_in=3600, refresh_token="ephemeral-renewal-for-test"))
        elif self.path == "/register":
            self.server.registrations.append(json.loads(body))
            self.send_json(dict(client_id="dynamic-client"))
        else:
            self.send_error(404)


def setup(api, configure=True):
    issuer = api.stack.enter_context(ThreadingHTTPServer(("127.0.0.1", 0), Issuer))
    issuer.grants, issuer.registrations = [], []
    issuer.origin = f"http://127.0.0.1:{issuer.server_port}"
    threading.Thread(target=issuer.serve_forever, args=(.03,), daemon=True).start()
    api.stack.callback(issuer.shutdown)
    if configure:
        path = api.codex / "config.toml"
        path.write_text('mcp_oauth_credentials_store="file"\n' + path.read_text() +
                        f'[mcp_servers.demo]\nurl="{issuer.origin}/mcp"\n'
                        '[mcp_servers.demo.oauth]\nclient_id="test-client"\n')
    return issuer


def callback(url, issuer):
    assert url.startswith(issuer.origin + "/authorize?")
    query = parse_qs(urlsplit(url).query)
    assert query["code_challenge_method"] == ["S256"]
    assert query["client_id"] == ["test-client"]
    redirect = query["redirect_uri"][0]
    assert urlsplit(redirect).hostname == "127.0.0.1"
    result = redirect + "?" + urlencode({"state": query["state"][0], "code": "demo-grant"})
    return result, query


def check_exchange(issuer, query):
    assert not issuer.registrations
    assert len(issuer.grants) == 1
    form = issuer.grants[0]
    assert form["code"] == ["demo-grant"]
    proof = hashlib.sha256(form["code_verifier"][0].encode()).digest()
    assert base64.urlsafe_b64encode(proof).decode().rstrip("=") == query["code_challenge"][0]


def run_cli(binary, manual=True, invalid=False):
    with Api(None) as api:
        issuer = setup(api, manual)
        args = ["login", "demo", "--no-browser", "--scopes", "read,offline_access"] if manual else [
            "add", "demo", "--url", issuer.origin + "/mcp", "--oauth-client-id", "test-client"]
        p = subprocess.Popen([binary, "--disable", "plugins", "mcp", *args],
                             cwd=api.ws, env=api.env, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                             stderr=subprocess.PIPE, bufsize=0)
        lines = []
        try:
            until = time.monotonic() + 18
            while time.monotonic() < until and select.select([p.stdout], [], [], 12)[0]:
                line = p.stdout.readline().decode().strip()
                if not line and p.poll() is not None:
                    break
                if line.startswith(issuer.origin):
                    break
                lines.append(line)
            else:
                raise AssertionError("authorization URL timeout")
            if not line.startswith(issuer.origin):
                raise AssertionError(("missing URL", p.stderr.read()[-460:]))
            address, query = callback(line, issuer)
            if manual:
                if invalid:
                    address = address.replace("/callback", "/wrong")
                sent = (address + "\n").encode()
            else:
                with urlopen(address, timeout=8) as response:
                    response.read()
                sent = None
            out, err = p.communicate(sent, timeout=15)
            for secret in (b"demo-grant", b"ephemeral-token-for-test", b"ephemeral-renewal-for-test"):
                assert secret not in out + err
            if invalid:
                assert p.returncode and not issuer.grants
                return
            assert not p.returncode, err[-300:]
            check_exchange(issuer, query)
            if binary == BIN:
                rows = json.loads(api.run(BIN, "mcp", "list", "--json").stdout)
                assert rows[0]["auth_status"] == "o_auth"
                assert "ephemeral-" not in json.dumps(rows)
                assert json.loads(api.run(BIN, "mcp", "logout", "demo", "--json").stdout)["removed"]
                assert not json.loads(api.run(BIN, "mcp", "logout", "demo", "--json").stdout)["removed"]
            return sorted(query.get("scope", [""])[0].split()), urlsplit(address).path.startswith("/callback/")
        finally:
            if p.poll() is None:
                p.kill()
            p.communicate()


def run_editor(binary):
    with Api(None) as api:
        issuer = setup(api)
        with Editor(api, binary) as e:
            e.initialize(experimental=True)
            start = e.call("mcpServer/oauth/login", name="demo", scopes=["read"], timeoutSecs=20)
            address, query = callback(start["authorizationUrl"], issuer)
            # Other methods keep progressing while the callback is pending.
            assert e.call("thread/list")["data"] == []
            with urlopen(address, timeout=8) as response:
                response.read()
            end = e.wait("mcpServer/oauthLogin/completed")["params"]
            assert end["loginId"] == start["loginId"]
            assert end["success"]
            check_exchange(issuer, query)
            assert "ephemeral-token-for-test" not in json.dumps(e.frames)
            return {k: end.get(k) for k in ("name", "threadId", "success", "error")}


class OAuth(unittest.TestCase):
    def test_pasted_redirect(self):
        self.assertEqual(run_cli(REFERENCE), run_cli(BIN))

    def test_mismatched_callback(self):
        run_cli(BIN, invalid=True)

    def test_editor(self):
        self.assertEqual(run_editor(REFERENCE), run_editor(BIN))

    def test_login_on_add(self):
        self.assertEqual(run_cli(REFERENCE, False), run_cli(BIN, False))

    def test_invalid_registration(self):
        with Api(None) as api:
            original = (api.codex / "config.toml").read_bytes()
            for args in [["--oauth-client-secret", "example"], ["--oauth-client-id", "client"],
                         ["--url", api.url, "--oauth-client-registration", "invalid"]]:
                p = api.run(BIN, "mcp", "add", "demo", *args, check=False)
                self.assertTrue(p.returncode)
                self.assertEqual(original, (api.codex / "config.toml").read_bytes())


if __name__ == "__main__":
    unittest.main(verbosity=2)
