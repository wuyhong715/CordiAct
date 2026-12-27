"""Client context, retention, replay and isolation in the v2 protocol."""
import json
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, function, message, sse

INJECT = "thread/inject_items"


def note(value, role="developer"):
    return {"type":"message", "role":role,
            "content":[{"type":"output_text" if role=="assistant" else "input_text", "text":value}]}


def held(item, policy="always"):
    return {"item":item, "retention":policy}


def fixture(_, n):
    return sse([message("ok", item=f"reply{n}")], n)


def trace(binary):
    with Api(fixture) as api, Editor(api, binary) as e:
        e.initialize()
        tid = e.start()
        call = function("exec_command", "old", cmd="printf unexpected > unexpected")
        output = {"type":"function_call_output", "call_id":"old", "output":"recorded"}
        for invalid in [[], [held(call)], [held(call), held(output,"alwaysInThread")],
                        [note("NO-PARTIAL"), {"type":"message","role":"user","content":"invalid"}]]:
            e.call(INJECT, threadId=tid, items=invalid, expected_error=-32600)
        batch = [note("prior-result", "assistant"), held(note("retained-client"), "alwaysInThread"),
                 held(note("prior-task", "user"), "alwaysInChildren"),
                 {"type":"function_call_output", "name":"send_message_to_thread",
                  "namespace":"codex_app", "output":"delegate"},
                 held(call), held(output),
                 {"type":"agent_message", "author":"/root", "recipient":"/root/child",
                  "content":[{"type":"input_text","text":"status"}]}]
        assert e.call(INJECT, threadId=tid, items=batch) == {}
        assert not api.requests and not (api.ws/"unexpected").exists()
        e.turn(tid, "first")
        e.complete()
        e.call(INJECT, threadId=tid, items=[note("after-first")])
        e.turn(tid, "second")
        e.complete()
        assert not (api.ws/"unexpected").exists()
        assert len(api.requests)==2 and "NO-PARTIAL" not in json.dumps(api.requests)
        turns=e.call("thread/read",threadId=tid,includeTurns=True)["thread"]["turns"]
        assert [[i["type"] for i in t["items"]] for t in turns]==[["userMessage","agentMessage"]]*2
        def capture(r):
            items=r["input"]
            at=next(i for i,x in enumerate(items) if "prior-result" in json.dumps(x))
            return [{k:v for k,v in x.items() if k!="id"} for x in items[at:]
                    if x.get("call_id")=="old" or x.get("type") in ("agent_message","function_call_output")
                    or any(m in json.dumps(x) for m in ("prior-", "retained-client", "after-first"))]
        return [capture(r) for r in api.requests]


class Injections(unittest.TestCase):
    def test_differential_items_and_errors(self):
        expected=trace(REFERENCE)
        self.assertEqual([len(i) for i in expected], [7, 8])
        self.assertEqual(trace(BIN), expected)

    def test_resume_and_compaction_preserve_retention(self):
        with Api(fixture) as api:
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                e.call(INJECT, threadId=tid, items=[
                    held(note("KEEP-A")), held(note("KEEP-B"), "alwaysInThread"),
                    held(note("DISCARD-C"), "alwaysInChildren"), note("DISCARD-D"),
                    held(function("exec_command", "test", cmd="printf KEEP-E")),
                    held(dict(type="function_call_output", call_id="test", output="KEEP-F"))])
            with Editor(api) as e:
                e.initialize()
                e.call("thread/resume", threadId=tid)
                e.call("thread/compact/start", threadId=tid)
                e.complete()
                self.assertIn("DISCARD-D", json.dumps(api.requests[0]["input"]))
            with Editor(api) as e:
                e.initialize()
                e.call("thread/resume", threadId=tid)
                e.turn(tid)
                e.complete()
                final=json.dumps(api.requests[-1]["input"])
                for name in ("KEEP-A","KEEP-B","KEEP-E","KEEP-F"):
                    self.assertEqual(final.count(name), 1)
                self.assertNotIn("DISCARD-", final)

    def test_children_receive_only_selected_history(self):
        for fork in (False, True):
            with self.subTest(fork=fork):
                seen=[]
                def model(r, n):
                    if r["client_metadata"]["thread_id"] != tid:
                        seen.append(json.dumps(r["input"]))
                        return sse([message("child done", item="child")], n)
                    if n==1:
                        call=function("spawn_agent","spawn",message="report",fork_context=fork)
                    else:
                        results={i["call_id"]:i["output"] for i in r["input"]
                                 if i.get("type")=="function_call_output" and i.get("call_id")}
                        if "wait" in results:
                            return sse([message("parent done")],n)
                        child=json.loads(results["spawn"])["agent_id"]
                        call=function("wait_agent","wait",targets=[child],timeout_ms=10000)
                    return sse([{**call, "namespace":"multi_agent_v1"}], n)
                with Api(model) as api, Editor(api) as e:
                    e.initialize()
                    tid=e.start()
                    e.call(INJECT,threadId=tid,items=[
                        held(note("MARK-A")), held(note("MARK-B"),"alwaysInThread"),
                        held(note("MARK-C"),"alwaysInChildren"), note("MARK-D")])
                    e.turn(tid, "Use a subagent for this task")
                    e.complete()
                    self.assertEqual(len(seen),1)
                    self.assertIn("MARK-A",seen[0])
                    self.assertNotIn("MARK-B",seen[0])
                    self.assertIn("MARK-C",seen[0])
                    self.assertEqual("MARK-D" in seen[0],fork)

    def test_unsupported_injection_is_atomic(self):
        with Api(fixture) as api, Editor(api) as e:
            e.initialize()
            tid=e.start()
            image=dict(type="input_image",image_url="https://example.invalid/p.png")
            for item in [dict(type="configuration_update",model="untrusted"),
                         dict(type="additional_tools",tools=[]),
                         dict(type="message",role="developer",content=[image]),
                         dict(type="function_call_output",output=[image]),
                         dict(type="message",role="system",content=[])]:
                e.call(INJECT, threadId=tid, items=[note("NEVER-ADDED"),item], expected_error=-32600)
            e.turn(tid)
            e.complete()
            self.assertNotIn("NEVER-ADDED",json.dumps(api.requests))
            self.assertEqual(api.requests[0]["model"],"gpt-5.5")


if __name__ == "__main__":
    unittest.main(verbosity=2)
