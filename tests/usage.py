"""Rate-limit snapshots against the pinned release and local HTTP / WebSocket peers."""
import json
import unittest
from accounts import isolate
from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, Handler, message, sse
from tui import Tty

READ = "account/rateLimits/read"
UPDATE = "account/rateLimits/updated"


class Usage(Handler):
    def end_headers(self):
        if self.command == "POST":
            self.send_header("x-codex-primary-used-percent", "34.25")
            self.send_header("x-codex-primary-window-minutes", "300")
            self.send_header("x-codex-primary-reset-at", "1900000000")
            self.send_header("x-codex-secondary-used-percent", "79.0")
            self.send_header("x-codex-secondary-window-minutes", "10080")
        super().end_headers()

    def do_GET(self):
        if self.path not in ("/v1/usage", "/v1/usage/"):
            self.send_error(404)
            return
        self.server.usage_headers.append({k.lower():v for k, v in self.headers.items()})
        if self.path.endswith("/"):
            self.send_response(307)
            self.send_header("Location", self.server.redirect)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        period = {"period": "month", "period_start": 1800000000, "period_end": 1802500000,
                  "current_usage_amount": {"unit": "usd", "amount": "2.50"},
                  "effective_usage_limit": self.server.cap}
        body = json.dumps({"reached": False, "usage_periods": [period]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def attach(api, configured=True):
    api.server.RequestHandlerClass = Usage
    api.server.usage_headers = []
    api.server.cap = {"unit": "usd", "amount": "10.00"}
    if configured:
        p = api.codex / "config.toml"
        p.write_text(p.read_text().replace('name = "Local Responses"',
                     f'name = "Local Responses"\nusage_url = "{api.url}/usage"\nenv_key = "DEMO_CREDIT_KEY"'))
        api.env["DEMO_CREDIT_KEY"] = "example-account-metering-fixture"


def mock(_request, n):
    return sse([message("metered", item="m"+str(n))], n)

def capture(binary):
    with Api(mock) as api:
        attach(api)
        with Editor(api, binary) as editor:
            editor.initialize()
            tid = editor.start()
            monthly = editor.call(READ, threadId=tid, excludeResetCreditDetails=True)
            api.server.cap = None
            uncapped = editor.call(READ)
            assert not api.requests
            assert len(api.server.usage_headers) == 2
            for headers in api.server.usage_headers:
                assert headers["authorization"] == "Bearer example-account-metering-fixture"
                assert "chatgpt-account-id" not in headers
            editor.turn(tid)
            editor.complete()
            updates = [f["params"] for f in editor.frames if f.get("method") == UPDATE]
            assert updates and updates[0]["rateLimits"]["primary"]["usedPercent"] == 34
            assert "example-account-metering-fixture" not in json.dumps([editor.frames, api.requests])
            return monthly, uncapped, updates[0]


def socket_update(binary):
    from websocket import enable

    def send(req, n):
        if req.get("generate") is False:
            yield from sse([], n)
            return
        window = {"used_percent": 32.5, "window_minutes": 300, "reset_at": 1900000000}
        yield {"type": "codex.rate_limits", "rate_limits": {"primary": window},
               "plan_type": "plus", "credits": {"has_credits": True, "unlimited": False, "balance": "25"}}
        yield from mock(req, n)

    with Api(send) as api:
        enable(api)
        with Editor(api, binary) as editor:
            editor.initialize()
            editor.turn(editor.start())
            editor.complete()
            rows = [f["params"] for f in editor.frames if f.get("method") == UPDATE
                    and f["params"]["rateLimits"]["primary"]]
            assert rows and rows[0]["rateLimits"]["primary"]["usedPercent"] == 33
            assert rows[0]["rateLimits"]["credits"]["balance"] == "25"
            return rows[0]


class Quota(unittest.TestCase):
    def test_custom_usage_and_sparse_events_match_release(self):
        monthly, uncapped, event = capture(BIN)
        self.assertEqual(monthly["rateLimits"]["individualLimit"]["remainingPercent"], 75)
        self.assertEqual(uncapped["rateLimits"]["individualLimit"]["limit"], "unlimited")
        self.assertEqual((monthly, uncapped, event), capture(REFERENCE))

    def test_websocket_updates(self):
        self.assertEqual(socket_update(BIN), socket_update(REFERENCE))

    def test_unavailable_and_opted_out(self):
        with Api(mock) as api:
            attach(api, configured=False)
            with Editor(api) as e:
                e.initialize([UPDATE])
                tid = e.start()
                unavailable = e.call(READ, threadId=tid, expected_error=-32600)
                self.assertEqual(unavailable["data"], {"reason":"usageUnavailable"})
                e.call(READ, threadId="missing", expected_error=-32600)
                e.turn(tid)
                e.complete()
                self.assertFalse(any(f.get("method") == UPDATE for f in e.frames))
            self.assertFalse(api.server.usage_headers)

    def test_custom_usage_must_have_same_origin_and_valid_amounts(self):
        with Api(mock) as api:
            attach(api)
            api.server.cap = {"amount": "n/a", "unit": "usd"}
            with Editor(api) as e:
                e.initialize()
                e.call(READ, expected_error=-32603)
                self.assertNotIn("example-account-metering-fixture", json.dumps(e.frames))
            result = api.run(BIN, "doctor", "-c",
                             'model_providers.fixture.usage_url="https://example.invalid/v1/usage"', check=False)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("same origin", result.stderr)
            self.assertEqual(len(api.server.usage_headers), 1)

    def test_preserves_meter_path_and_refuses_redirect(self):
        with Api(mock) as api, Api(None) as other:
            attach(api)
            attach(other, configured=False)
            api.server.redirect = other.url + "/usage"
            config = api.codex / "config.toml"
            config.write_text(config.read_text().replace('/v1/usage"', '/v1/usage/"'))
            with Editor(api) as e:
                e.initialize()
                e.call(READ, expected_error=-32603)
                self.assertNotIn("example-account-metering-fixture", json.dumps(e.frames))
            self.assertEqual(len(api.server.usage_headers), 1)
            self.assertFalse(other.server.usage_headers)
            self.assertFalse(api.requests or other.requests)

    def test_no_account_and_api_key_never_query_chatgpt(self):
        with Api(None) as api:
            isolate(api, True)
            with Editor(api) as e:
                e.initialize()
                self.assertIn("codex account", e.call(READ, expected_error=-32600)["message"])
            api.env["OPENAI_API_KEY"] = "test-only-key"
            with Editor(api) as e:
                e.initialize()
                self.assertIn("chatgpt", e.call(READ, expected_error=-32600)["message"])
                self.assertNotIn("test-only-key", json.dumps(e.frames))

    def test_status_is_explicit_and_does_not_send_an_extra_model_turn(self):
        with Api(mock) as api:
            attach(api)
            with Tty(api, "--no-subagents") as ui:
                ui.expect("开始编程对话")
                ui.send("test\r")
                ui.expect("metered")
                self.assertFalse(api.server.usage_headers)
                ui.send("/status\r")
                ui.expect("剩余 66%")
                ui.expect("剩余 21%")
                ui.expect("2.50 / 10.00 USD")
                self.assertEqual(len(api.requests), 1)
                self.assertEqual(len(api.server.usage_headers), 1)
                ui.exit()


if __name__ == "__main__":
    unittest.main(verbosity=2)
