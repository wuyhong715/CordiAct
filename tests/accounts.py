"""Exercise local editor auth with an isolated home, no real credentials or issuer."""
import json
import socket
import time
import unittest
from urllib.parse import parse_qs, urlsplit
from uuid import uuid4

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, message, sse


def isolate(api, openai):
    api.env.update(HTTPS_PROXY="http://127.0.0.1:1", HTTP_PROXY="http://127.0.0.1:1",
                   NO_PROXY="localhost,127.0.0.1", BROWSER="/bin/false")
    if openai:
        (api.codex/"config.toml").write_text("check_for_update_on_startup=false\n")


def exercise(binary, openai):
    fake = "local-fixture-api-key-" + uuid4().hex
    with Api(None) as api:
        isolate(api,openai)
        with Editor(api,binary) as e:
            e.initialize()
            out = [e.call("account/read")]
            out.append(e.call("account/login/cancel", loginId=str(uuid4())))
            out.append(e.call("account/login/start", type="apiKey", apiKey=fake))
            out.append(e.wait("account/login/completed")["params"])
            out.append(e.wait("account/updated")["params"])
            out.append(e.call("account/read"))
            assert (api.codex/"auth.json").stat().st_mode & 0o077 == 0
            out.append(e.call("account/logout"))
            out.append(e.wait("account/updated")["params"])
            out.append(e.call("account/read"))
            assert fake not in json.dumps(e.frames)
            return out


class Accounts(unittest.TestCase):
    def test_login_status_and_logout_match_release(self):
        for openai in (False, True):
            with self.subTest(openai=openai):
                data = exercise(BIN,openai)
                self.assertEqual(data[5]["account"], {"type":"apiKey"} if openai else None)
                self.assertEqual(data[0], data[-1])
                self.assertEqual(data, exercise(REFERENCE,openai))

    def test_provider_isolation_and_no_secret_echo(self):
        fake="local-fixture-" + uuid4().hex
        with Api(lambda _req,n:sse([message("ok")],n)) as api:
            isolate(api,False)
            with Editor(api) as e:
                e.initialize(["account/updated"])
                tid = e.start()
                managed = e.start(modelProvider="openai")
                e.call("account/login/start",type="apiKey",apiKey=fake)
                e.wait("account/login/completed")
                loaded=e.call("thread/loaded/list")["data"]
                self.assertIn(tid,loaded)
                self.assertNotIn(managed,loaded)
                e.turn(tid)
                e.complete()
                self.assertNotIn("authorization",api.headers[0])
                self.assertNotIn(fake,json.dumps(api.requests))
                e.call("account/login/start",type="apiKey",apiKey=fake+" invalid",expected_error=-32602)
                e.call("account/login/cancel",loginId="malformed",expected_error=-32602)
                e.call("account/logout")
                self.assertNotIn(fake,json.dumps(e.frames))
                self.assertFalse(any(f.get("method")=="account/updated" for f in e.frames))

    def test_cancel_browser_callback_and_disconnect(self):
        # Do not interrupt another developer's login on the registered port.
        def available():
            with socket.socket() as probe:
                try:
                    probe.bind(("127.0.0.1",1455))
                    return True
                except OSError:
                    return False

        def released():
            deadline = time.monotonic() + 5
            while time.monotonic() < deadline:
                if available(): return True
                time.sleep(.03)
            return False

        if not available():
            self.skipTest("another process is using the login callback port")
        with Api(None) as api:
            isolate(api,True)
            for disconnect in (False,True):
                with Editor(api) as e:
                    e.initialize()
                    login=e.call("account/login/start",type="chatgpt",codexStreamlinedLogin=True)
                    self.assertEqual(login["type"],"chatgpt")
                    url=urlsplit(login["authUrl"])
                    self.assertEqual(url.scheme,"https")
                    self.assertEqual(url.hostname,"auth.openai.com")
                    redirect=parse_qs(url.query)["redirect_uri"][0]
                    self.assertEqual(redirect,"http://127.0.0.1:1455/auth/callback")
                    self.assertFalse(available())
                    e.call("thread/start",expected_error=-32600)
                    if not disconnect:
                        missing=e.call("account/login/cancel",loginId=str(uuid4()))
                        self.assertEqual(missing,{"status":"notFound"})
                        result=e.call("account/login/cancel",loginId=login["loginId"])
                        self.assertEqual(result,{"status":"canceled"})
                        done=next(f["params"] for f in e.frames if f.get("method")=="account/login/completed")
                        self.assertEqual(done["loginId"],login["loginId"])
                        self.assertFalse(done["success"])
                        self.assertIsNone(e.call("account/read")["account"])
                        self.assertTrue(released())
                self.assertTrue(released())
                self.assertFalse((api.codex/"auth.json").exists())


if __name__ == "__main__":
    unittest.main(verbosity=2)
