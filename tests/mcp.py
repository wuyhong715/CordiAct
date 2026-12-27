"""Compare a credential-free local MCP server on the pinned release and port."""
import json
import subprocess
import sys
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from mcp_fixture import respond
from parity import BIN, REFERENCE, code
from responses import Api, function, sse, message

SERVER = Path(__file__).with_name("mcp_fixture.py").resolve()


def configure(api, extra="", mode="approve"):
    log = api.tmp/"mcp.log"
    with (api.codex/"config.toml").open("a") as f:
        f.write(f'''
[mcp_servers.fixture]
command={json.dumps(sys.executable)}
args=[{json.dumps(str(SERVER))}]
default_tools_approval_mode="{mode}"
disabled_tools=["not_allowed"]
{extra}
[mcp_servers.fixture.env]
LOG={json.dumps(str(log))}
''')
    return log


def count(name="count_letters"):
    return {**function(name, "invoke", word="test"), "namespace":"mcp__fixture"}


def receipt(api, key):
    return next(i for i in api.requests[-1]["input"]
                if i.get("call_id")==key and i["type"].endswith("output"))


def capture(binary, nested=False):
    def fixture(_request,n):
        if n==1 and nested:
            return sse([code("text(await tools.mcp__fixture__count_letters({word:'test'}))","invoke")],n)
        if n==1:
            return sse([dict(type="tool_search_call",execution="client",
                             arguments={"query":"fixture count_letters","limit":8},
                             id="tsc_1",call_id="find",status="completed")],n)
        if n==2 and not nested:
            return sse([count()],n)
        return sse([message("done")],n)
    with Api(fixture) as api:
        log=configure(api)
        result=api.run(binary,"exec","--json","-m","gpt-6.3-astra" if nested else "gpt-5.5",
                       "--no-subagents","check")
        calls=log.read_text().splitlines()
        assert calls.count("tools/list")==2, calls
        assert calls.count("tools/call")==1, calls
        events=[json.loads(i) for i in result.stdout.splitlines()]
        items=[{k:v for k,v in e["item"].items() if k!="id"}
               for e in events if e.get("item",{}).get("type")=="mcp_tool_call"]
        assert [x["status"] for x in items]==["in_progress","completed"]
        output=receipt(api,"invoke")["output"]
        if nested:
            assert json.loads(output[1]["text"])["content"][0]["text"]=="4"
            return items
        assert output[0]["text"].startswith("Wall time: ") and output[1]["text"]=="4"
        discovery=receipt(api,"find")["tools"]
        assert len(discovery)==1 and len(discovery[0]["tools"])==1
        assert discovery[0]["tools"][0]["name"]=="count_letters"
        return items,discovery,api.requests[0]["tools"]


def resource_result(binary):
    tasks = [function("list_mcp_resources","all"),
             function("list_mcp_resources","one",server="fixture"),
             function("list_mcp_resource_templates","templates"),
             function("read_mcp_resource","read",server="fixture",uri="fixture://notes")]
    with Api(lambda _,n: sse(tasks if n==1 else [message("done")],n)) as api:
        configure(api)
        api.run(binary,"exec","--json","--no-subagents","read")
        results=[json.loads(receipt(api,t["call_id"])["output"]) for t in tasks]
        assert results[0]["resources"][0]["server"]=="fixture"
        assert results[-1]["contents"][0]["text"]=="MCP_RESOURCE_MARKER"
        return results


class Http(BaseHTTPRequestHandler):
    def log_message(self,*_):
        pass

    def do_GET(self):
        self.send_error(405)

    do_DELETE = do_GET

    def do_POST(self):
        self.server.auth.append(self.headers.get("authorization"))
        obj=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append(obj["method"])
        res=respond(obj)
        body=json.dumps(res).encode() if res is not None else b""
        self.send_response(200 if body else 202)
        self.send_header("Content-Type","application/json")
        self.send_header("Content-Length",str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class Mcp(unittest.TestCase):
    def test_manage_mcp_from_cli(self):
        with Api(lambda _,n:sse([message("done")],n)) as api:
            config=api.codex/"config.toml"
            with config.open("a") as f:
                f.write("# keep comments\n")
            log=api.tmp/"mcp log"
            api.run(BIN,"mcp","add","unit","--env",f"LOG={log}","--",sys.executable,str(SERVER))
            api.run(BIN,"mcp","add","remote","--url","https://example.invalid/mcp",
                    "--bearer-token-env-var","FIXTURE_MARKER")
            rows=json.loads(api.run(BIN,"mcp","list","--json").stdout)
            self.assertEqual([row["name"] for row in rows],["remote","unit"])
            self.assertNotIn(str(log),json.dumps(rows))
            self.assertNotIn("FIXTURE_MARKER",json.dumps(rows))
            unit=json.loads(api.run(BIN,"mcp","get","unit","--json").stdout)
            self.assertEqual(unit["transport"],rows[1]["transport"])
            self.assertEqual(unit["transport"]["env"]["LOG"],"<redacted>")
            self.assertEqual(rows[1]["auth_status"],"unsupported")
            self.assertIn("enabled_tools",unit)
            self.assertNotIn("auth_status",unit)
            self.assertFalse(log.exists())
            api.run(BIN,"mcp","remove","remote")
            api.run(BIN,"exec","check")
            self.assertIn("tools/list",log.read_text())
            api.run(BIN,"mcp","remove","unit")
            self.assertEqual(json.loads(api.run(BIN,"mcp","list","--json").stdout),[])
            self.assertIn("# keep comments",config.read_text())
            self.assertEqual(config.stat().st_mode&0o077,0)

    def test_discovery_and_call(self):
        self.assertEqual(capture(REFERENCE),capture(BIN))

    def test_nested_call(self):
        self.assertEqual(capture(REFERENCE,True),capture(BIN,True))

    def test_resources(self):
        self.assertEqual(resource_result(REFERENCE),resource_result(BIN))

    def test_filter_and_per_tool_approval(self):
        for name in ["count_letters","not_allowed"]:
            with self.subTest(name=name),Api(lambda _,n:sse([count(name)] if n==1 else [message("done")],n)) as api:
                log=configure(api,'[mcp_servers.fixture.tools.count_letters]\napproval_mode="prompt"')
                api.run(BIN,"exec","--json","check")
                self.assertNotIn("tools/call",log.read_text())
                result=receipt(api,"invoke")["output"]
                self.assertRegex(result,"rejected|unsupported")

    def test_service_errors(self):
        for required in [True,False]:
            with self.subTest(required=required),Api(lambda _,n:sse([message("done")],n)) as api:
                with (api.codex/"config.toml").open("a") as f:
                    f.write('[mcp_servers.broken]\ncommand="/missing/fixture"\nrequired='+str(required).lower()+'\n')
                result=api.run(BIN,"exec","check",check=False)
                self.assertEqual(result.returncode!=0,required,result.stderr)
                self.assertEqual(len(api.requests),0 if required else 1)

    def test_streamable_http(self):
        with ThreadingHTTPServer(("127.0.0.1",0),Http) as http:
            http.calls=[]
            http.auth=[]
            threading.Thread(target=http.serve_forever,args=(0.03,),daemon=True).start()
            try:
                with Api(lambda _,n:sse([count()] if n==1 else [message("done")],n)) as api:
                    api.env["FIXTURE_HEADER"]="test-only-credential"
                    with (api.codex/"config.toml").open("a") as f:
                        f.write(f'''[mcp_servers.fixture]
url="http://127.0.0.1:{http.server_port}/mcp"
bearer_token_env_var="FIXTURE_HEADER"
default_tools_approval_mode="approve"
required=true
''')
                    result=api.run(BIN,"exec","--json","check")
                    self.assertIn("tools/call",http.calls)
                    self.assertEqual(set(http.auth),{"Bearer test-only-credential"})
                    self.assertEqual(receipt(api,"invoke")["output"][1]["text"],"4")
                    self.assertNotIn("test-only-credential",result.stdout+result.stderr+json.dumps(api.requests))
            finally:
                http.shutdown()

    def test_cancel_call(self):
        with Api(lambda _,n:sse([count()],n)) as api:
            log=configure(api)
            with (api.codex/"config.toml").open("a") as f:
                f.write('DELAY="30"\n')
            with subprocess.Popen([BIN,"exec","--json","check"],env=api.env,cwd=api.ws,
                                  stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True) as p:
                try:
                    for _ in range(200):
                        if log.exists() and "tools/call" in log.read_text():
                            break
                        time.sleep(.05)
                    self.assertIn("tools/call",log.read_text())
                    p.send_signal(2)
                    stdout,_=p.communicate(timeout=8)
                    self.assertNotEqual(p.returncode,0)
                    self.assertIn("turn.failed",stdout)
                finally:
                    if p.poll() is None:
                        p.kill()


if __name__=="__main__":
    unittest.main(verbosity=2)
