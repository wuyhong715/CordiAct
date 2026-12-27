"""Pinned Codex hook discovery, explicit trust and turn behavior in a throwaway home."""
import collections
import json
import shlex
import sys
import unittest

from app_server import Editor
from marketplace import OPTIONS, put, run, sample
from parity import BIN, REFERENCE
from responses import Api, function, message, sse
from tui import reply

EVENTS = ("PreModelRequest PostModelRequest PreToolUse PermissionRequest PostToolUse "
          "PreCompact PostCompact SessionStart SessionEnd UserPromptSubmit SubagentStart "
          "SubagentStop Stop Interrupt").split()

PROBE = r"""
import json,sys
d = json.load(sys.stdin)
event = d["hook_event_name"]
with open("hooks.log", "a") as f:
    print(json.dumps(d,ensure_ascii=False),file=f)
result = {"hookEventName":event}
if event in ("UserPromptSubmit","SessionStart","PreToolUse","PostToolUse"):
    result["additionalContext"] = "hook-context-" + event
    if event=="PreToolUse":
        if d["tool_input"]["command"].startswith("touch"):
            result.update(permissionDecision="deny",permissionDecisionReason="blocked by fixture")
        elif d["tool_input"]["command"]=="printf initial":
            result.update(permissionDecision="allow",updatedInput={"command":"printf rewritten"})
    print(json.dumps({"hookSpecificOutput":result}))
elif event=="Stop" and d.get("last_assistant_message")=="unfinished" and not d["stop_hook_active"]:
    print(json.dumps({"decision":"block","reason":"check the changes"}))
"""


def prepare(api, events=EVENTS):
    file=api.ws/"hook_probe.py"
    put(file, PROBE)
    cmd=shlex.join([sys.executable, "-I", str(file)])
    put(api.codex/"hooks.json", {"hooks":{event:[{
        **({"matcher":"^Bash$"} if event.endswith("ToolUse") else {}),
        "hooks":[{"type":"command","command":cmd}]
    }] for event in events}})


def metadata(api, binary, opts=()):
    with Editor(api, binary, opts=opts) as e:
        e.initialize(experimental=True)
        return e.call("hooks/list")["data"][0]


def approve(api, rows):
    with (api.codex/"config.toml").open("a") as f:
        for row in rows:
            declaration,_,content=row["currentHash"].partition("/")
            print("[hooks.state."+json.dumps(row["key"])+"]", file=f)
            print("trusted_hash="+json.dumps(declaration),file=f)
            if content:
                print("trusted_content_hash="+json.dumps(content),file=f)


def events(api):
    file=api.ws/"hooks.log"
    return [json.loads(line) for line in file.read_text().splitlines()] if file.exists() else []


def invoke(api, binary, opts=(), value="make it"):
    with Editor(api, binary, opts=opts) as editor:
        editor.initialize(experimental=True)
        tid=editor.start(sandbox="workspace-write")
        editor.turn(tid,value)
        editor.complete()
        runs = [frame["params"]["run"] for frame in editor.frames if frame.get("method")=="hook/completed"]
        started = [frame["params"]["run"] for frame in editor.frames if frame.get("method")=="hook/started"]
        assert collections.Counter(r["id"] for r in runs)==collections.Counter(r["id"] for r in started)
        return runs


def trace(binary):
    def fixture(_,n):
        return sse([function("exec_command","call_x",cmd="printf hello") if n==1 else message("done")],n)
    with Api(fixture) as api:
        prepare(api)
        approve(api, metadata(api, REFERENCE)["hooks"])
        runs=invoke(api,binary)
        payloads=events(api)
        assert len(api.requests)==2, len(api.requests)
        markers=[]
        for item in api.requests[-1]["input"]:
            if item.get("call_id")=="call_x":
                markers.append(item["type"])
            for part in item.get("content",[]):
                value=part.get("text","")
                if value=="make it" or value.startswith("hook-context-"):
                    markers.append((item["role"],value))
        assert ("user","make it") in markers
        assert len(markers)==7, markers
        request_ids = [v["request_id"] for v in payloads if v["hook_event_name"]=="PreModelRequest"]
        assert len(set(request_ids))==2
        assert request_ids==[v["request_id"] for v in payloads if v["hook_event_name"]=="PostModelRequest"]
        for row in payloads:
            if row["hook_event_name"]=="PostModelRequest":
                assert row["status"]=="completed" and row["token_usage"]["total_tokens"]>0
            for key in ("session_id","turn_id","thread_id","request_id","cwd","transcript_path"):
                if key in row:
                    row[key]=bool(row[key])
        return (markers,
                sorted((r["eventName"],r["handlerType"],r["scope"],r["status"],r["executionMode"]) for r in runs),
                sorted(payloads, key=lambda r:r["hook_event_name"]))


class Hooks(unittest.TestCase):
    maxDiff=4096

    def test_release_declarations_and_untrusted(self):
        with Api(reply) as api:
            prepare(api)
            put(api.ws/".codex/hooks.json",{"hooks":{"PreToolUse":[{"matcher":"Bash","hooks":[
                {"type":"command","command":"true","statusMessage":"checking","timeout":7}]}]}})
            official=metadata(api, REFERENCE)
            self.assertEqual(len(official["hooks"]),len(EVENTS)+1)
            self.assertEqual(metadata(api,BIN),official)
            self.assertFalse(invoke(api,BIN))
            self.assertFalse(events(api))
            approve(api,official["hooks"])
            self.assertEqual(metadata(api,BIN),metadata(api,REFERENCE))
            put(api.codex/"hooks.json",{"hooks":{"UserPromptSubmit":[{"hooks":[
                {"type":"command","command":"echo changed > unexpected"}]}]}})
            edited=metadata(api,BIN)
            self.assertEqual(edited,metadata(api,REFERENCE))
            self.assertEqual(edited["hooks"][0]["trustStatus"],"modified")
            self.assertFalse(invoke(api,BIN))
            self.assertFalse((api.ws/"unexpected").exists())

    def test_release_notifications_context_and_stdin(self):
        self.assertEqual(trace(BIN),trace(REFERENCE))

    def test_denial_and_updated_input(self):
        def fixture(_,n):
            action=(function("exec_command","deny",cmd="touch forbidden") if n==1 else
                    function("exec_command","update",cmd="printf initial") if n==2 else message("done"))
            return sse([action],n)
        for binary in (REFERENCE,BIN):
            with self.subTest(binary=binary), Api(fixture) as api:
                prepare(api,["PreToolUse","PostToolUse"])
                approve(api,metadata(api,REFERENCE)["hooks"])
                runs=invoke(api,binary)
                self.assertFalse((api.ws/"forbidden").exists())
                self.assertIn("blocked",[r["status"] for r in runs])
                receipts={i["call_id"]:i["output"] for i in api.requests[-1]["input"] if i["type"]=="function_call_output"}
                self.assertIn("blocked by fixture",receipts["deny"])
                self.assertIn("rewritten",receipts["update"])
                self.assertEqual([i["tool_input"]["command"] for i in events(api) if i["hook_event_name"]=="PostToolUse"],["printf rewritten"])

    def test_stop_feedback(self):
        for binary in (REFERENCE,BIN):
            with self.subTest(binary=binary), Api(lambda _,n:sse([message("unfinished" if n==1 else "finished")],n)) as api:
                prepare(api,["Stop"])
                approve(api,metadata(api,REFERENCE)["hooks"])
                invoke(api,binary)
                self.assertEqual([row["stop_hook_active"] for row in events(api)],[False,True])
                self.assertIn("check the changes",json.dumps(api.requests[1]["input"]))

    def test_package_trust_is_bound_to_contents(self):
        with Api(reply) as api:
            root,plugin,_=sample(api)
            put(plugin/"hooks/hooks.json",{"hooks":{"SessionStart":[{"hooks":[
                {"type":"command","command":'cat "$CODEX_PLUGIN_ROOT/consent.txt"'}]}]}})
            put(plugin/"consent.txt","verified-fixture")
            run(api,BIN,"plugin","marketplace","add",str(root))
            run(api,BIN,"plugin","add","sample@debug")
            rows=metadata(api,REFERENCE,OPTIONS)
            self.assertEqual(len(rows["hooks"]),1)
            self.assertEqual(metadata(api,BIN,OPTIONS),rows)
            approve(api,rows["hooks"])
            self.assertEqual(metadata(api,BIN,OPTIONS),metadata(api,REFERENCE,OPTIONS))
            runs=invoke(api,BIN,OPTIONS)
            self.assertEqual(runs[0]["status"],"completed",runs)
            self.assertIn("verified-fixture",json.dumps(api.requests[-1]["input"]))
            put(api.codex/"plugins/cache/debug/sample/1.2.3/consent.txt","unapproved-fixture")
            self.assertEqual(metadata(api,BIN,OPTIONS)["hooks"][0]["trustStatus"],"modified")
            self.assertFalse(invoke(api,BIN,OPTIONS))
            self.assertNotIn("unapproved-fixture",json.dumps(api.requests[-1]["input"]))


if __name__=="__main__":
    unittest.main(verbosity=2)
