"""Local-only Responses fixture used to compare the two different agent loops."""
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import contextlib
import json
import os
import subprocess
import shutil
import tempfile
import threading


def message(text, phase="final_answer", item="reply"):
    return dict(type="message", status="completed", role="assistant", phase=phase, id=item,
                content=[dict(type="output_text", text=text, annotations=[])])


def function(name, call_id, **args):
    return dict(type="function_call", name=name, call_id=call_id, id="fc_"+call_id,
                arguments=json.dumps(args, ensure_ascii=False), status="completed")


def patch(text, call_id="patch_1"):
    return dict(type="custom_tool_call", name="apply_patch", call_id=call_id,
                id="ct_"+call_id, input=text, status="completed")


def sse(items, number=1, end=None):
    response = f"resp_{number}"
    yield dict(type="response.created", response={"id": response, "status": "in_progress"})
    for idx, item in enumerate(items):
        content = item.get("content", [])
        part = item.copy()
        if item.get("type") == "message":
            part.update(content=[],status="in_progress")
        yield dict(type="response.output_item.added", output_index=idx, item=part)
        if content and item.get("type") == "message":
            value = content[0]["text"]
            for token in [value[:2],value[2:]]:
                if token:
                    yield dict(type="response.output_text.delta", item_id=item["id"],delta=token,
                               output_index=idx,content_index=0)
        yield dict(type="response.output_item.done", output_index=idx, item=item)
    obj=dict(id=response,status="completed",output=items,usage=dict(
        input_tokens=10*number, output_tokens=4*number, total_tokens=14*number,
        input_tokens_details=dict(cached_tokens=number),output_tokens_details=dict(reasoning_tokens=number)))
    if end is not None:
        obj['end_turn']=end
    yield dict(type="response.completed",response=obj)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        callback=getattr(self.server,"catalog",None)
        if callback is None:
            self.send_error(404)
            return
        try:
            status,headers,body=callback(self.path,self.headers)
            self.send_response(status)
            self.send_header("Content-Type","application/json")
            self.send_header("Content-Length",str(len(body)))
            for key,value in headers.items():
                self.send_header(key,value)
            self.end_headers()
            self.wfile.write(body)
        except (BrokenPipeError,ConnectionResetError):
            pass
        except BaseException as e:
            self.server.exceptions.append(e)
            self.send_error(500)

    def do_POST(self):
        try:
            n=int(self.headers.get("Content-Length","0"))
            if not 0 < n < 50_000_000 or self.path!="/v1/responses":
                self.send_error(404)
                return
            request=json.loads(self.rfile.read(n))
            self.server.requests.append(request)
            self.server.seen_headers.append(dict((k.lower(),v) for k,v in self.headers.items()))
            number=len(self.server.requests)
            result=self.server.callback(request,number)
            if isinstance(result,int):
                self.send_error(result)
                return
            self.send_response(200)
            self.send_header('Content-Type','text/event-stream')
            self.end_headers()
            for event in result:
                row=json.dumps(event,ensure_ascii=False)
                self.wfile.write(f"event: {event['type']}\ndata: {row}\n\n".encode())
                self.wfile.flush()
        except (BrokenPipeError,ConnectionResetError):
            pass
        except BaseException as e:
            self.server.exceptions.append(e)
            self.send_error(500)


def system_path():
    helper = os.environ.get("CORDIACT_TEST_BWRAP_DIR")
    return ((helper+":") if helper else "")+"/usr/bin:/bin"


def check_headers(headers, body):
    """Only compare correlation fields, never provider-specific request metadata."""
    meta = body["client_metadata"]
    assert headers["session-id"] == meta["session_id"]
    assert headers["thread-id"] == headers["x-client-request-id"] == meta["thread_id"]
    assert headers["originator"] == meta["originator"]
    assert "session_id" not in headers
    for key in ["x-codex-window-id", "x-openai-subagent", "x-codex-parent-thread-id"]:
        assert headers.get(key) == meta.get(key)
    direct = json.loads(headers["x-codex-turn-metadata"])
    payload = json.loads(meta["x-codex-turn-metadata"])
    for key in ["installation_id", "thread_id", "turn_id"]:
        assert direct[key] == payload[key]


class Api:
    """Use distinct temporary homes. Never read caller accounts or Codex configuration."""
    def __init__(self, callback):
        self.stack=contextlib.ExitStack()
        self.tmp=Path(self.stack.enter_context(tempfile.TemporaryDirectory(prefix='ca-rs-')))
        self.ws=self.tmp/'project'
        self.ws.mkdir()
        self.home=self.tmp/'home'
        self.home.mkdir()
        self.codex=self.home/'.codex'
        self.codex.mkdir(mode=0o700)
        self.server=self.stack.enter_context(ThreadingHTTPServer(('127.0.0.1',0),Handler))
        self.url=f"http://127.0.0.1:{self.server.server_port}/v1"
        self.requests=self.server.requests=[]
        self.server.callback=callback
        self.server.exceptions=[]
        self.headers=self.server.seen_headers=[]
        threading.Thread(target=self.server.serve_forever,args=(0.03,),daemon=True).start()
        self.stack.callback(self.server.shutdown)
        (self.codex/"config.toml").write_text(f'''model = "gpt-5.5"
model_provider = "fixture"
check_for_update_on_startup = false
[model_providers.fixture]
name = "Local Responses"
base_url = "{self.url}"
wire_api = "responses"
requires_openai_auth = false
supports_websockets = false
request_max_retries = 0
stream_max_retries = 0
[projects."{self.ws}"]
trust_level = "trusted"
''')
        bindir=self.tmp/"bin"
        bindir.mkdir()
        (bindir/"node").symlink_to(os.environ.get("CORDIACT_NODE") or shutil.which("node"))
        self.env={'HOME':str(self.home),'CODEX_HOME':str(self.codex),'CORDIACT_HOME':str(self.codex),
                  'PATH':str(bindir)+':'+system_path(),'LANG':'C.UTF-8','NO_COLOR':'1',
                  'TERM':'xterm-256color','SHELL':'/bin/bash','RUST_LOG':'off'}
        subprocess.run(['git','init','-q'],cwd=self.ws,check=True,env=self.env)

    def run(self, binary, *args, input="", check=True, timeout=65, **kw):
        # Keep release comparisons independent of the online plugin catalog.
        oracle = os.environ.get("CODEX_ORACLE", "/usr/local/bin/codex")
        flags = ["--disable", "plugins"] if Path(binary) == Path(oracle) else []
        p=subprocess.run([str(binary),*flags,*args],cwd=self.ws,env=self.env,
                         capture_output=True,text=True,timeout=timeout,input=input,**kw)
        if self.server.exceptions:
            raise self.server.exceptions[0]
        if check and p.returncode:
            raise AssertionError((p.returncode,p.stdout[-1024:],p.stderr[-1024:]))
        return p

    def __enter__(self):
        return self

    def __exit__(self,*_):
        self.stack.close()
