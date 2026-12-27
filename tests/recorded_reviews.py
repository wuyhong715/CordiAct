"""Recorded assessments do not grant, modify, dispatch, or start a turn."""
import json
import threading
import unittest

from app_server import Editor
from guardian import ask, verdict
from injections import INJECT, note
from mcp import configure, count
from parity import BIN, PATCH, REFERENCE
from permissions import cmd, request, sequence
from responses import Api, function, message, patch, sse

METHOD="thread/guardianReview"
EVIDENCE=dict(messages=[dict(role="user",text="ROOT-USER"),dict(role="assistant",text="ROOT-ASSISTANT")],
              missingUserInstructions=True, missingAssistantContext=True)


def action(request, cwd):
    value="".join(c.get("text","") for c in request["input"][-1]["content"])
    data=value.split("Planned action JSON:\n",1)[1].split("\n>>> APPROVAL REQUEST END",1)[0]
    planned=json.loads(data.replace(str(cwd),"WORKSPACE"))
    planned.pop("turn_id",None)
    return planned


def capture(binary):
    def model(req,n):
        reviewing = req["client_metadata"].get("x-openai-subagent")=="guardian"
        return sse([verdict(n%2==1) if reviewing else message("ok")],n)
    with Api(model) as api:
        log=configure(api)
        with Editor(api,binary) as e:
            e.initialize(experimental=True)
            tid=e.start(ephemeral=True,approvalPolicy="on-request",
                        config={"features.request_permissions_tool":True})
            e.call(INJECT,threadId=tid,items=[note("WORKER-TASK","user")])
            calls=[ask(command="printf NOT-RUN > executed"),patch(PATCH),request("out"),count(),
                   cmd("plain","pwd",login=False,tty=True,workdir="sub")]
            answers=[]
            for i,call in enumerate(calls):
                others={"rootEvidence":EVIDENCE} if i==0 else {}
                result=e.call(METHOD,threadId=tid,toolCall=call,**others)
                assert result["callId"]==call["call_id"]
                assert result["assessment"]["outcome"]==("allow" if i%2==0 else "deny")
                assert ("usedRootEvidence" in result)==(i==0)
                answers.append(result)
            assert len(api.requests)==len(calls)
            primary=api.requests[0]
            assert primary["prompt_cache_key"]=="guardian:"+tid
            first=json.dumps(primary["input"][-1])
            assert all(marker in first for marker in ("ROOT-USER","ROOT-ASSISTANT","WORKER-TASK","NOT-RUN"))
            assert "ROOT-USER" not in json.dumps(api.requests[1]["input"])
            assert not (api.ws/"executed").exists() and not (api.ws/"note.txt").exists()
            assert "tools/call" not in log.read_text().splitlines()
            assert not any(f.get("method","").startswith(("turn/","item/")) for f in e.frames)
            tasks=[action(r,api.ws) for r in api.requests]
            e.turn(tid,"continue")
            e.complete()
            normal=json.dumps(api.requests[-1])
            assert "WORKER-TASK" in normal
            for marker in ["ROOT-USER","ROOT-ASSISTANT","NOT-RUN","fixture verdict"]:
                assert marker not in normal
            return answers,tasks


def invalid(binary):
    with Api(lambda _,n:sse([verdict()],n)) as api, Editor(api,binary) as e:
        e.initialize(experimental=True)
        tid=e.start()
        errors=[]
        def refused(call, **other):
            error=e.call(METHOD,threadId=tid,toolCall=call,expected_error=-32600,**other)
            errors.append(error["code"])
        refused(ask())
        refused(request("."))
        refused(cmd("x","pwd"),rootEvidence=EVIDENCE)
        tid=e.start(approvalPolicy="on-request",ephemeral=True)
        refused(ask(),rootEvidence={**EVIDENCE,"messages":EVIDENCE["messages"][1:]})
        refused({**ask(),"status":"in_progress"})
        refused({**ask(),"call_id":" "})
        refused({**ask(),"encrypted_function_args":["encrypted"]})
        refused(function("write_stdin","stdin",session_id=123))
        refused(function("exec_command","no-args"))
        refused(cmd("remote","pwd",environment_id="other"))
        refused(count("not_allowed"))
        e.call(INJECT,threadId=tid,items=[request("."),dict(type="function_call_output",
                                                           call_id="grant",output="{}")])
        refused(ask())
        tid=e.start(environments=[])
        refused(cmd("absent","pwd"))
        assert not api.requests
        return errors


class Recorded(unittest.TestCase):
    def test_release_actions_and_isolation(self):
        expected=capture(REFERENCE)
        self.assertEqual([x["tool"] for x in expected[1]],
                         ["exec_command","apply_patch","request_permissions","mcp_tool_call","exec_command"])
        self.assertEqual(capture(BIN),expected)

    def test_invalid_calls_are_not_sampled(self):
        self.assertEqual(invalid(BIN),invalid(REFERENCE))

    def test_never_grants_or_caches_and_fails_closed(self):
        repeated=ask(command="printf no > executed")
        with Api(sequence(verdict(),message("broken"),repeated,message("done"))) as api, Editor(api) as e:
            e.initialize(experimental=True)
            tid=e.start(approvalPolicy="on-request")
            self.assertEqual(e.call(METHOD,threadId=tid,toolCall=repeated)["assessment"]["outcome"],"allow")
            e.call(METHOD,threadId=tid,toolCall=repeated,expected_error=-32603)
            e.turn(tid)
            approval=e.wait("item/commandExecution/requestApproval")
            e.send({"id":approval["id"],"result":{"decision":"decline"}})
            e.complete()
            self.assertFalse((api.ws/"executed").exists())
            saves=list((api.codex/"sessions").rglob("*.jsonl"))
            self.assertEqual(len(saves),1)
            self.assertNotIn("fixture verdict",saves[0].read_text())

    def test_busy_thread_and_close_do_not_block_other_threads(self):
        ready=threading.Event()
        done=threading.Event()
        def model(req,n):
            if n==1:
                ready.set()
                done.wait(8)
                return sse([verdict()],n)
            return sse([message("ok")],n)
        try:
            with Api(model) as api, Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.start(approvalPolicy="on-request")
                rid=e.begin(METHOD,threadId=tid,toolCall=ask())
                self.assertTrue(ready.wait(5))
                other=e.start()
                e.turn(other)
                e.complete()
                e.call(INJECT,threadId=tid,items=[note("blocked")],expected_error=-32600)
                e.call("thread/unsubscribe",threadId=tid)
                self.assertEqual(e.wait(reply=rid)["error"]["code"],-32603)
        finally:
            done.set()

    def test_disallowed_by_profile_or_missing_capability(self):
        with Api(lambda r,n:500) as api:
            with Editor(api) as e:
                e.initialize()
                e.call(METHOD,threadId=e.start(),toolCall=cmd("plain","pwd"),expected_error=-32600)
            (api.codex/"rules").mkdir()
            (api.codex/"rules/default.rules").write_text('prefix_rule(pattern=["printf"],decision="forbidden")\n')
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.start(approvalPolicy="on-request")
                e.call(METHOD,threadId=tid,toolCall=ask(),expected_error=-32600)
            self.assertFalse(api.requests)


if __name__=="__main__":
    unittest.main(verbosity=2)
