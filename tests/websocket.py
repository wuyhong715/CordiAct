"""Loopback Responses websocket and upgrade refusal, never contact a provider."""
from base64 import b64encode
from hashlib import sha1
import json
import struct
import unittest
from parity import BIN, code
from responses import Api, Handler, function, message, sse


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
            self.assertEqual(headers["authorization"],"Bearer fixture-ws-marker")
            self.assertEqual(headers["openai-beta"],"responses_websockets=2026-02-06")
            self.assertNotIn("fixture-ws-marker",json.dumps(api.requests)+result.stdout+result.stderr)
            self.assertIn("finished",result.stdout)
            if refuse:
                self.assertEqual(len(api.headers),2)
                self.assertIn("HTTP",result.stderr)
            else:
                self.assertEqual(api.headers,[])
                for req in api.requests:
                    self.assertEqual(req["type"],"response.create")
                    self.assertTrue(req["stream"])
                    self.assertFalse(req["store"])
                if nested:
                    self.assertIn("4",json.dumps(api.requests[-1]["input"][-1]))
                else:
                    self.assertEqual(api.requests[-1]["input"][-1]["output"],"Plan updated")

    def test_reuse(self):
        self.run_case()

    def test_code_mode(self):
        self.run_case(nested=True)

    def test_upgrade_refused_once(self):
        self.run_case(refuse=True)


if __name__=="__main__":
    unittest.main(verbosity=2)
