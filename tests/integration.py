"""Black-box tests for the installed client, TS loop and unmodified Rust components."""
import base64
import json
import os
from pathlib import Path
import pty
import select
import signal
import subprocess
import time
import unittest

from parity import BIN, ROOT, PATCH, code
from responses import Api, function, message, patch, sse

DEFAULT_ARGS = ["exec", "--json", "--no-subagents"]


def events(proc):
    return [json.loads(line) for line in proc.stdout.splitlines()]


def outputs(req):
    return [i["output"] for i in req["input"] if i["type"].endswith("_call_output")]


def model(*batches):
    def fixture(_request, n):
        if n <= len(batches):
            return sse(batches[n-1], n)
        if n > len(batches) + 1:
            raise AssertionError("too many model requests")
        return sse([message("done")], n)
    return fixture


class Client(unittest.TestCase):
    def test_isolated_login(self):
        with Api(model()) as api:
            def status():
                return json.loads(api.run(BIN, "login", "status", "--json", check=False).stdout)["mode"]
            self.assertIsNone(status())
            fake = "test-only-anonymous-api-key"
            p = api.run(BIN, "login", "--with-api-key", input=fake+"\n")
            self.assertNotIn(fake, p.stdout+p.stderr)
            self.assertEqual(status(), "api_key")
            self.assertEqual((api.codex / "auth.json").stat().st_mode & 0o077, 0)
            api.run(BIN, *DEFAULT_ARGS, "do not send account state")
            self.assertNotIn("authorization", api.headers[0])
            self.assertNotIn(fake, json.dumps(api.requests))
            api.run(BIN, "logout")
            self.assertIsNone(status())

    def test_credentials_are_route_specific(self):
        with Api(model([function("exec_command","env",cmd="env")])) as api:
            api.env.update(OPENAI_API_KEY="openai-test-marker", LOCAL_PROVIDER_KEY="fixture-test-marker")
            p=api.run(BIN, *DEFAULT_ARGS, "-c", "model_providers.fixture.env_key=LOCAL_PROVIDER_KEY", "environment")
            self.assertEqual(api.headers[0].get("authorization"), "Bearer fixture-test-marker")
            self.assertNotIn("chatgpt-account-id",api.headers[0])
            self.assertNotIn("-test-marker", json.dumps(api.requests)+p.stdout+p.stderr)
            p=api.run(BIN, *DEFAULT_ARGS, "-c", "model_providers.fixture.requires_openai_auth=true", "x", check=False)
            self.assertNotEqual(p.returncode,0)
            self.assertEqual(len(api.requests),2)

    def test_compiler_context_and_output(self):
        with Api(model()) as api:
            (api.ws/"AGENTS.md").write_text("stale instructions")
            (api.ws/"AGENTS.override.md").write_text("workspace hint")
            skill=api.ws/".agents/skills/testing"
            skill.mkdir(parents=True)
            (skill/"SKILL.md").write_text("---\nname: testing\ndescription: test skill\n---\nBODY-ONLY")
            schema=api.tmp/"schema.json"
            schema.write_text('{"type":"object","additionalProperties":false,"properties":{}}')
            last=api.tmp/"last"
            api.run(BIN,*DEFAULT_ARGS,"--ephemeral","--effort","high","--output-schema",str(schema),"-o",str(last),"-",input="hello\n")
            req=api.requests[0]
            self.assertEqual(req["input"][-1]["content"][0]["text"], "hello\n")
            body=json.dumps(req["input"])
            self.assertIn("workspace hint",body)
            self.assertNotIn("stale instructions",body)
            self.assertIn("testing/SKILL.md",body)
            self.assertNotIn("test skill",body)
            self.assertNotIn("BODY-ONLY",body)
            self.assertEqual(req["reasoning"]["effort"],"high")
            self.assertEqual(req["text"]["format"]["schema"],json.loads(schema.read_text()))
            self.assertEqual(last.read_text(),"done")
            self.assertFalse(list(api.codex.rglob("rollout-*.jsonl")))

    def test_resume_and_fork(self):
        with Api(lambda req,n:sse([message("answer-"+str(n),item="item_"+str(n))],n)) as api:
            original=events(api.run(BIN,*DEFAULT_ARGS,"first"))[0]["thread_id"]
            resumed=events(api.run(BIN,"exec","resume",original,"--json","second"))[0]["thread_id"]
            self.assertEqual(resumed,original)
            fork=events(api.run(BIN,"exec","fork",original,"--json","branch"))[0]["thread_id"]
            self.assertNotEqual(fork,original)
            self.assertIn("answer-2",json.dumps(api.requests[-1]["input"]))
            api.run(BIN,"exec","resume",original,"third")
            self.assertNotIn("branch",[i.get("content",[{}])[0].get("text") for i in api.requests[-1]["input"]])
            index=json.loads(api.run(BIN,"sessions","--json").stdout)
            self.assertEqual({s["id"] for s in index},{original,fork})
            self.assertFalse(list((api.codex/"sessions").rglob("*.lock")))

    def test_resume_torn_tail_and_writer_lock(self):
        import fcntl
        with Api(lambda _,n:sse([message("answer-"+str(n))],n)) as api:
            original = events(api.run(BIN,*DEFAULT_ARGS,"first"))[0]["thread_id"]
            path = next((api.codex/"sessions").rglob("*.jsonl"))
            with path.open("ab") as f:
                f.write(b'{"type":"response_item","payload":{"type":"function_call","name":"exec_command","call_id":"unfinished"}}\n')
                f.write(b'{"timestamp":')
                f.flush()
                fcntl.flock(f.fileno(), fcntl.LOCK_EX)
                blocked = api.run(BIN,"exec","resume",original,"second",check=False)
                self.assertNotEqual(blocked.returncode,0)
                self.assertIn("already in use",blocked.stderr)
            api.run(BIN,"exec","resume",original,"second")
            self.assertEqual(len(api.requests),2)
            self.assertIn("Tool execution interrupted",json.dumps(api.requests[-1]["input"]))
            self.assertEqual(next(path.parent.glob("*.partial-*")).read_bytes(),b'{"timestamp":')
            for line in path.read_text().splitlines():
                json.loads(line)
            path.write_bytes(path.read_bytes().rstrip(b"\n"))
            api.run(BIN,"exec","resume",original,"third")
            for line in path.read_text().splitlines():
                json.loads(line)
            self.assertIn("answer-2",json.dumps(api.requests[-1]["input"]))

    def test_unfinished_stream_never_edits(self):
        with Api(lambda _r,n:list(sse([patch(PATCH)],n))[:-1]) as api:
            p=api.run(BIN,*DEFAULT_ARGS,"-s","workspace-write","incomplete",check=False,timeout=15)
            self.assertNotEqual(p.returncode,0)
            self.assertEqual(events(p)[-1]["type"],"turn.failed")
            self.assertFalse((api.ws/"note.txt").exists())
            self.assertEqual(len(api.requests),1)

    def test_duplicate_call_id_does_not_repeat(self):
        with Api(model([patch(PATCH),patch(PATCH)])) as api:
            p=api.run(BIN,*DEFAULT_ARGS,"-s","workspace-write","duplicate",check=False)
            self.assertNotEqual(p.returncode,0)
            self.assertIn("duplicate call_id",p.stdout)
            self.assertFalse((api.ws/"note.txt").exists())

    def test_follow_up_and_summary(self):
        def respond(req,n):
            if n==1:return sse([message("fixture-marker-before-compact",phase="commentary",item="first")],n,False)
            if n==2:return sse([message("summary",item="compact")],n)
            if n==3:return sse([message("complete")],n,True)
            raise AssertionError(n)
        with Api(respond) as api:
            p=api.run(BIN,*DEFAULT_ARGS,"-c","model_auto_compact_token_limit=1","run")
            self.assertEqual(events(p)[-1]["usage"]["input_tokens"],60)
            self.assertFalse(api.requests[1].get("tools"))
            self.assertIn("summary",json.dumps(api.requests[2]["input"][-1]))
            self.assertNotIn("fixture-marker-before-compact",json.dumps(api.requests[2]["input"][-1]))

    def test_extension_and_plan(self):
        first=[function("update_plan","plan",plan=[{"step":"verify","status":"in_progress"}]),
               function("fixture_length","size",text="开发")]
        with Api(model(first)) as api:
            p=api.run(BIN,*DEFAULT_ARGS,"--enable","plan_tool","--plugin",str(ROOT/"examples/plugin/length.ts"),"tools")
            self.assertIn("todo_list",p.stdout)
            self.assertEqual(outputs(api.requests[-1]),["Plan updated",'{"length":2}'])
            self.assertTrue(any(i.get("name")=="fixture_length" for i in api.requests[0]["tools"]))

    def test_plugin_observer_errors_and_disposal_order(self):
        with Api(model()) as api:
            plugin = api.tmp / "observer.mjs"
            plugin.write_text("""
export default {
  id: "observer",
  activate(api) {
    api.onEvent(async (event) => {
      event.type = "changed";
      await Promise.resolve();
      throw Error("observer rejected");
    });
    api.onEvent((event) => console.error("event:" + event.type));
    api.dispose(() => console.error("dispose:first"));
    api.dispose(async () => { console.error("dispose:second"); throw Error("cleanup failed"); });
    api.dispose(() => console.error("dispose:third"));
  }
};
""")
            p = api.run(BIN, *DEFAULT_ARGS, "--plugin", str(plugin), "test", check=False)
            self.assertNotEqual(p.returncode, 0)
            self.assertIn("cleanup failed", p.stderr)
            self.assertNotIn("observer rejected", p.stderr)
            self.assertNotIn("event:changed", p.stderr)
            self.assertIn("event:thread.started", p.stderr)
            self.assertEqual(events(p)[-1]["type"], "turn.completed")
            self.assertEqual([s for s in p.stderr.splitlines() if s.startswith("dispose:")],
                             ["dispose:third", "dispose:second", "dispose:first"])
            self.assertEqual(len(api.requests), 1)

    def test_invalid_extension_ids_and_tools_fail_before_sampling(self):
        with Api(None) as api:
            plugin = api.tmp / "invalid.mjs"
            for body in ("{ activate() {} }",
                         "{ id: 'test', activate(api){api.tool({parameters:{type:'object'},run(){}})} }",
                         "{ id: 'test', activate(api){api.onEvent(null)} }",
                         "{ id: 'test', activate(api){api.dispose(null)} }"):
                plugin.write_text("export default " + body)
                p = api.run(BIN, *DEFAULT_ARGS, "--plugin", str(plugin), "test", check=False)
                self.assertNotEqual(p.returncode, 0)
                self.assertIn("invalid", p.stderr)
            self.assertFalse(api.requests)

    def test_image_bytes(self):
        with Api(model([function("view_image","image",path="pixel.png")])) as api:
            path=api.ws/"pixel.png"
            path.write_bytes(base64.b64decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="))
            api.run(BIN,*DEFAULT_ARGS,"image","-i",str(path))
            parts=api.requests[0]["input"][-1]["content"]
            self.assertEqual(parts[0]["text"], f'<image name=[Image #1] path="{path}">')
            self.assertEqual([p["text"] for p in parts[2:]],["</image>","image"])
            value=parts[1]
            self.assertTrue(value["image_url"].startswith("data:image/png;base64,"))
            self.assertEqual(outputs(api.requests[-1])[0][0]["type"],"input_image")


class OperatingSystem(unittest.TestCase):
    def test_doctor(self):
        with Api(model()) as api:
            obj=json.loads(api.run(BIN,"doctor","--json").stdout)
            self.assertTrue(obj["system"])
            self.assertEqual(obj["agent"],"typescript")
            self.assertEqual(obj["sandbox"],"workspace-write")
            self.assertEqual(api.requests,[])

    def test_rules_are_loaded_by_the_system(self):
        with Api(model([function("exec_command","a",cmd="printf SHOULD_NOT_RUN")])) as api:
            (api.codex/"rules").mkdir()
            (api.codex/"rules/default.rules").write_text('prefix_rule(pattern=["printf"], decision="forbidden")\n')
            api.run(BIN,*DEFAULT_ARGS,"check")
            self.assertIn("forbidden",outputs(api.requests[1])[0])

    def test_no_unsandboxed_fallback(self):
        with Api(model([function("exec_command","write",cmd="printf bad > file")])) as api:
            p=api.run(BIN,*DEFAULT_ARGS,"-s","read-only","check")
            self.assertFalse((api.ws/"file").exists())
            self.assertEqual([e["item"]["status"] for e in events(p) if e["type"]=="item.completed" and e["item"]["type"]=="command_execution"],["failed"])

    def test_network_private_state_and_metadata(self):
        with Api(model()) as api:
            private=api.codex/"private"
            private.write_text("secret-marker")
            cmd=("printf ok > result; printf bad > .git/bad; cat "+str(private)+"; "
                 "python3 -c 'import socket;socket.create_connection((\"127.0.0.1\","+str(api.server.server_port)+"),1)' && echo CONNECTED")
            api.server.callback=model([function("exec_command","test",cmd=cmd)])
            api.run(BIN,*DEFAULT_ARGS,"-s","workspace-write","check boundary")
            self.assertEqual((api.ws/"result").read_text(),"ok")
            self.assertFalse((api.ws/".git/bad").exists())
            output=outputs(api.requests[-1])[0]
            self.assertNotIn("secret-marker",output)
            self.assertNotIn("CONNECTED",output)
            self.assertNotIn("Process exited with code 0",output)

    def test_exec_and_stdin(self):
        first=function("exec_command","start",cmd='read -r word; printf "answered: %s" "$word"',tty=True,yield_time_ms=200)
        second=function("write_stdin","write",session_id=1,chars="CordiAct\n",yield_time_ms=5000)
        with Api(model([first],[second])) as api:
            api.run(BIN,*DEFAULT_ARGS,"test pty")
            output=outputs(api.requests[-1])
            self.assertIn("Process running with session ID 1",output[0])
            self.assertIn("answered: CordiAct",output[1])

    def test_cancel(self):
        command=function("exec_command","sleep",cmd="touch started; sleep 2; touch too-late",yield_time_ms=10000)
        with Api(model([command])) as api:
            with subprocess.Popen([BIN,*DEFAULT_ARGS,"-s","workspace-write","interrupt"],env=api.env,cwd=api.ws,
                                  stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,stderr=subprocess.PIPE,text=True) as proc:
                end=time.monotonic()+15
                while time.monotonic()<end and not (api.ws/"started").exists() and proc.poll() is None:
                    time.sleep(.03)
                self.assertTrue((api.ws/"started").exists())
                proc.send_signal(signal.SIGINT)
                stdout,stderr=proc.communicate(timeout=10)
                self.assertEqual(proc.returncode,130,stderr)
                self.assertIn("turn.failed",stdout)
            time.sleep(2.2)
            self.assertFalse((api.ws/"too-late").exists())

    def test_terminal(self):
        with Api(model([patch(PATCH)])) as api:
            master,slave=pty.openpty()
            proc=subprocess.Popen([BIN,"--no-subagents","-s","read-only","-a","on-request"],
                                  cwd=api.ws,env=api.env,stdin=slave,stdout=slave,stderr=slave)
            os.close(slave)
            stream=bytearray()
            def expect(needle,timeout=15):
                end=time.monotonic()+timeout
                while time.monotonic()<end and needle.encode() not in stream:
                    if select.select([master],[],[],.1)[0]:
                        try:stream.extend(os.read(master,8192))
                        except OSError:break
                self.assertIn(needle.encode(),stream,stream[-500:].decode(errors="replace"))
                stream.clear()
            try:
                expect("›")
                os.write(master,b"run\r")
                expect("yes")
                os.write(master,b"no\r")
                expect("done")
                self.assertFalse((api.ws/"note.txt").exists())
                expect("›")
                os.write(master,b"/exit\r")
                self.assertEqual(proc.wait(timeout=8),0)
            finally:
                if proc.poll() is None:proc.kill();proc.wait()
                os.close(master)


class CodeMode(unittest.TestCase):
    def test_yield_wait_and_store(self):
        first=code("store('v', {n:42}); text('early'); await yield_control(); await new Promise(r=>setTimeout(r,160)); text('late')","first")
        follow=function("wait","later",cell_id="1",yield_time_ms=2000)
        follow["namespace"]="functions"
        final=code("text(load('v')); text([typeof process,typeof require,typeof fetch,typeof console]);","saved")
        with Api(model([first],[follow],[final])) as api:
            api.run(BIN,*DEFAULT_ARGS,"-m","gpt-6.3-astra","code")
            items=outputs(api.requests[-1])
            self.assertIn("early",str(items[0]))
            self.assertIn("late",str(items[1]))
            self.assertIn('{"n":42}',str(items[2]))
            self.assertIn('["undefined","undefined","undefined","undefined"]',str(items[2]))

    def test_infinite_cell_does_not_block_host(self):
        with Api(model([code("for (;;) {}","bound")])) as api:
            result=api.run(BIN,*DEFAULT_ARGS,"-m","gpt-6.3-astra","bounded",timeout=15)
            self.assertIn("Script failed",str(outputs(api.requests[-1])[0]))
            self.assertEqual(events(result)[-1]["type"],"turn.completed")


if __name__=="__main__":
    unittest.main(verbosity=2)
