"""Compare the official v1 and v2 agent task flow with deterministic child replies."""
import json
import re
import threading
import unittest
from parity import BIN, REFERENCE
from responses import Api, function, sse, message


def collaboration(binary, v2):
    name="collaboration" if v2 else "multi_agent_v1"
    model="gpt-6.3-astra" if v2 else "gpt-5.5"
    parent=None
    child=None
    step=0
    waiting=threading.Event()
    def fixture(request,n):
        nonlocal parent,child,step
        current=request["client_metadata"]["thread_id"]
        if not parent:
            parent=current
        if current!=parent:
            assert request["prompt_cache_key"]==parent
            child=current
            assert waiting.wait(timeout=5)
            return sse([message("child complete",item="worker")],1)
        step+=1
        if step==1:
            task=function("spawn_agent","spawn", message="reply child complete",
                          **({"task_name":"task_one","fork_turns":"none"} if v2 else {}))
        elif step==2:
            result=next(json.loads(i["output"]) for i in request["input"] if i.get("call_id")=="spawn" and "output" in i)
            if v2:
                assert result["task_name"]=="/root/task_one"
            task=function("wait_agent","wait",timeout_ms=10000,**({} if v2 else {"targets":[result["agent_id"]]}))
            waiting.set()
        elif step==3 and v2:
            task=function("list_agents","list")
        else:
            return sse([message("parent complete")],step)
        task["namespace"]=name
        return sse([task],step)

    with Api(fixture) as api:
        proc=api.run(binary,"exec","--json","-m",model,"Use a subagent for this task",timeout=30)
        assert parent and child and parent!=child
        req=next(r for r in reversed(api.requests) if r["client_metadata"]["thread_id"]==parent)
        assert "child complete" in json.dumps(req["input"])
        if v2:
            result=next(i["output"] for i in req["input"] if i.get("call_id")=="list" and "output" in i)
            assert "child complete" in result
        rows=[json.loads(line.replace(parent,"ROOT").replace(child,"CHILD")) for line in proc.stdout.splitlines()]
        return [e for e in rows if e.get("item",{}).get("type")=="collab_tool_call" or e["type"] in ["thread.started","turn.completed"]]


def discover(binary):
    def fixture(request,n):
        if n==1:
            return sse([dict(type="tool_search_call",execution="client",arguments={"query":"multi_agent_v1 spawn_agent wait_agent send_input resume_agent close_agent",
                             "limit":5},id="tsc_search",call_id="find",status="completed")],n)
        return sse([message("found")],n)
    with Api(fixture) as api:
        proc=api.run(binary,"exec","--json","search for subagents")
        out=next(i for i in api.requests[-1]["input"] if i["type"]=="tool_search_output")
        assert re.fullmatch(r"tso_[0-9a-f-]+",out.pop("id"))
        tools=out["tools"][0]["tools"]
        tools.sort(key=lambda x:x["name"])
        assert '"tool_search"' in proc.stdout
        return out


class Agents(unittest.TestCase):
    def test_v1(self):
        self.assertEqual(collaboration(REFERENCE,False),collaboration(BIN,False))

    def test_v2(self):
        self.assertEqual(collaboration(REFERENCE,True),collaboration(BIN,True))

    def test_discovery(self):
        self.assertEqual(discover(REFERENCE),discover(BIN))

    def test_no_subagents(self):
        def model(_,n):
            task=function("spawn_agent","disabled",message="no child",task_name="child")
            task["namespace"]="collaboration"
            return sse([task if n==1 else message("done")],n)
        with Api(model) as api:
            api.run(BIN,"exec","--no-subagents","-m","gpt-6.3-astra","check")
            self.assertEqual(len(api.requests),2)
            self.assertIn("unsupported call",json.dumps(api.requests[-1]["input"][-1]))


if __name__=="__main__":
    unittest.main(verbosity=2)
