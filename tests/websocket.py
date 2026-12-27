"""Loopback Responses websocket and upgrade refusal, never contact a provider."""
from base64 import b64encode
from hashlib import sha1
import json
import struct
import unittest
from app_server import Editor
from parity import BIN, REFERENCE, code
from responses import Api, Handler, function, message, sse, check_headers


class Upgrade(Handler):
    protocol_version = "HTTP/1.1"
    def _read(self, size):
        b=self.rfile.read(size)
        if len(b)!=size:
            raise EOFError()
        return b

    def _receive(self):
        parts=[]
        while True:
            flag, length=self._read(2)
            if flag & 15 == 8:
                raise EOFError()
            assert length & 128
            length &= 127
            if length==126:
                length=struct.unpack("!H",self._read(2))[0]
            elif length==127:
                length=struct.unpack("!Q",self._read(8))[0]
            assert length<=10_000_000
            mask=self._read(4)
            data=self._read(length)
            parts.append(bytes(x^mask[i%4] for i,x in enumerate(data)))
            if flag&128:
                return json.loads(b"".join(parts))

    def do_GET(self):
        if self.headers.get("Upgrade","").lower()!="websocket":
            self.send_error(404)
            return
        self.close_connection=True
        self.server.seen.append((self.path,dict((k.lower(),v) for k,v in self.headers.items())))
        if self.server.refuse:
            self.send_error(426)
            return
        # RFC 6455 opening handshake for the local test endpoint.
        raw=self.headers["Sec-WebSocket-Key"]+"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        self.send_response(101)
        self.send_header("Upgrade","websocket")
        self.send_header("Connection","Upgrade")
        self.send_header("Sec-WebSocket-Accept",b64encode(sha1(raw.encode("ascii")).digest()).decode("ascii"))
        self.end_headers()
        self.connection.settimeout(15)
        try:
            while True:
                obj=self._receive()
                self.server.requests.append(obj)
                n=len(self.server.requests)
                for event in self.server.callback(obj,n):
                    data=json.dumps(event).encode()
                    assert len(data)<65536
                    length=bytes([len(data)]) if len(data)<126 else b"\x7e"+struct.pack("!H",len(data))
                    self.wfile.write(b"\x81"+length+data)
                    self.wfile.flush()
        except (EOFError,BrokenPipeError,ConnectionResetError):
            pass
        except Exception as err:
            self.server.exceptions.append(err)


def enable(api):
    api.server.RequestHandlerClass=Upgrade
    api.server.seen=[]
    api.server.refuse=False
    cfg=api.codex/"config.toml"
    cfg.write_text(cfg.read_text().replace("supports_websockets = false","supports_websockets = true"))


def responses(obj,n):
    if obj.get("generate") is False:
        # The release may pre-warm the socket with only the initial prompt.
        return sse([],n)
    return sse([message("finished",item="reply_"+str(n))],n)


def conversation(binary):
    with Api(responses) as api:
        enable(api)
        with Editor(api,binary) as e:
            e.initialize()
            tid=e.start()
            for k in range(3):
                e.turn(tid,"user"+str(k),**(dict(model="gpt-5.4") if k==2 else {}))
                e.complete()
        frames=[(i,r) for i,r in enumerate(api.requests) if r.get("generate") is not False]
        assert len(frames)==3 and len(api.server.seen)==1
        (i,b),(_,c)=frames[1:]
        assert b["previous_response_id"]=="resp_"+str(i)
        assert b["client_metadata"]["turn_id"] != c["client_metadata"]["turn_id"]
        assert "previous_response_id" not in c and "user0" in json.dumps(c["input"])
        return [(r["type"], r["role"], r["content"][0]["text"]) for r in b["input"]]


class Websocket(unittest.TestCase):
    def run_case(self,refuse=False,nested=False):
        def fixture(_,n):
            if n==1:
                if nested:
                    return sse([code("text(2+2)","a")],n)
                return sse([function("update_plan","a",plan=[{"step":"test","status":"completed"}])],n)
            assert n==2
            return sse([message("finished")],n)
        with Api(fixture) as api:
            api.server.RequestHandlerClass=Upgrade
            api.server.seen=[]
            api.server.refuse=refuse
            api.env["WS_TEST_TOKEN"]="fixture-ws-marker"
            result=api.run(BIN,"exec","--json","--no-subagents","--enable","plan_tool",
                           "-m","gpt-6.3-astra" if nested else "gpt-5.5",
                           "-c","model_providers.fixture.supports_websockets=true",
                           "-c","model_providers.fixture.env_key=WS_TEST_TOKEN","test")
            self.assertEqual(len(api.server.seen),1,result.stderr)
            self.assertEqual(len(api.requests),2,result.stdout[-500:])
            path, headers=api.server.seen[0]
            self.assertEqual(path,"/v1/responses")
            check_headers(headers,api.requests[0])
            self.assertEqual(headers["authorization"],"Bearer fixture-ws-marker")
            self.assertEqual(headers["openai-beta"],"responses_websockets=2026-02-06")
            self.assertNotIn("fixture-ws-marker",json.dumps(api.requests)+result.stdout+result.stderr)
            self.assertIn("finished",result.stdout)
            if refuse:
                self.assertEqual(len(api.headers),2)
                for hdr, body in zip(api.headers,api.requests,strict=True):
                    check_headers(hdr,body)
                self.assertIn("HTTP",result.stderr)
                for r in api.requests:
                    self.assertFalse({"previous_response_id","continuation","request"}.intersection(r))
                self.assertGreater(len(api.requests[-1]["input"]),2)
            else:
                self.assertEqual(api.headers,[])
                for req in api.requests:
                    self.assertEqual(req["type"],"response.create")
                    self.assertTrue(req["stream"])
                    self.assertFalse(req["store"])
                self.assertNotIn("previous_response_id",api.requests[0])
                self.assertEqual(api.requests[1]["previous_response_id"],"resp_1")
                self.assertEqual(len(api.requests[1]["input"]),1)
                if nested:
                    self.assertIn("4",json.dumps(api.requests[-1]["input"][-1]))
                else:
                    self.assertEqual(api.requests[-1]["input"][-1]["output"],"Plan updated")

    def test_next_user_turn_and_model_switch_match_the_release(self):
        self.assertEqual(conversation(BIN),conversation(REFERENCE))

    def test_new_instructions_and_permissions_force_full_context(self):
        with Api(responses) as api:
            enable(api)
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                e.turn(tid,"first")
                e.complete()
                (api.ws/"AGENTS.md").write_text("NEW INSTRUCTIONS")
                e.turn(tid,"second")
                e.complete()
                e.turn(tid,"third",sandboxPolicy=dict(type="workspaceWrite",writableRoots=[],
                       networkAccess=False,excludeTmpdirEnvVar=True,excludeSlashTmp=True))
                e.complete()
                e.turn(tid,"fourth")
                e.complete()
            self.assertEqual(len(api.requests),4)
            for r in api.requests[1:3]:
                self.assertNotIn("previous_response_id",r)
                self.assertIn("NEW INSTRUCTIONS",json.dumps(r["input"]))
                self.assertIn("first",json.dumps(r["input"]))
            self.assertEqual(api.requests[3]["previous_response_id"],"resp_3")
            self.assertEqual(len(api.requests[3]["input"]),1)

    def test_dropped_response_reconnects_with_full_history(self):
        def fixture(req,n):
            if n==2:
                raise EOFError()
            return responses(req,n)
        with Api(fixture) as api:
            enable(api)
            cfg=api.codex/"config.toml"
            cfg.write_text(cfg.read_text().replace("stream_max_retries = 0","stream_max_retries = 1"))
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                for value in ["first","second","third"]:
                    e.turn(tid,value)
                    e.complete()
            self.assertEqual(len(api.server.seen),2)
            self.assertEqual(len(api.requests),4)
            self.assertEqual(api.requests[1]["previous_response_id"],"resp_1")
            self.assertNotIn("previous_response_id",api.requests[2])
            self.assertIn("first",json.dumps(api.requests[2]["input"]))
            self.assertIn("second",json.dumps(api.requests[2]["input"]))
            self.assertEqual(api.requests[3]["previous_response_id"],"resp_3")

    def test_reuse(self):
        self.run_case()

    def test_code_mode(self):
        self.run_case(nested=True)

    def test_upgrade_refused_once(self):
        self.run_case(refuse=True)


if __name__=="__main__":
    unittest.main(verbosity=2)
