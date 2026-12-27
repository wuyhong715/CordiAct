"""Pinned multi-agent prompts, tool catalogs and nested task delivery."""
import json
import threading
import unittest

from app_server import Editor
from parity import BIN, REFERENCE, code
from responses import Api, function, message, sse


def tool(name, key, **kwargs):
    return {**function(name, key, **kwargs), "namespace":"collaboration"}


def visible(req):
    tools=req.get("tools", req["input"][0].get("tools", []))
    return [(g.get("name"),[t["name"] for t in g.get("tools",[])]) for g in tools]


def prompts(req):
    return [c["text"] for i in req["input"] if i.get("role")=="developer"
            for c in i.get("content",[]) if c.get("text","").startswith(("<multi_agent_","<tools>"))]


def catalog(binary, model, effort="low", config=""):
    def fixture(req,n):
        if n==1 and req["input"][0]["type"]=="additional_tools":
            return sse([code("text(ALL_TOOLS.map(t=>t.name))", "list")],n)
        return sse([message("ok")],n)
    with Api(fixture) as api:
        if config:
            with (api.codex/"config.toml").open("a") as f:
                f.write(config)
        with Editor(api,binary) as editor:
            editor.initialize()
            tid=editor.start(model=model)
            editor.turn(tid,effort=effort)
            editor.complete()
            initial=api.requests[0]
            outputs=[i["output"] for i in api.requests[-1]["input"]
                     if i.get("call_id")=="list" and "output" in i]
            names=json.loads(outputs[0][1]["text"]) if outputs else []
            return visible(initial),prompts(initial),names


def tree(binary):
    levels={}
    counts={}
    observed={}
    waiting={0:threading.Event(),1:threading.Event()}
    lock=threading.Lock()
    def respond(req,n):
        m=req["client_metadata"]
        tid=m["thread_id"]
        with lock:
            if tid not in levels:
                level=0 if not levels else 1+levels[m["x-codex-parent-thread-id"]]
                levels[tid]=level
                counts[tid]=0
                observed[level]=(visible(req),[p for p in prompts(req) if p.startswith("<multi_agent_")],m)
            level=levels[tid]
            counts[tid]+=1
            step=counts[tid]
        assert level in (0,1,2)
        if level<2 and step==1:
            answer=tool("spawn_agent",f"spawn{level}",message="delegate or report",
                        task_name="branch" if not level else "leaf",fork_turns="none")
        elif level<2 and step==2:
            waiting[level].set()
            answer=tool("wait_agent",f"wait{level}",timeout_ms=10000)
        else:
            if level:
                assert waiting[level-1].wait(6)
            if level<2:
                mail=[i for i in req["input"] if i.get("type")=="agent_message"]
                assert any(i["author"]==("/root/branch/leaf" if level else "/root/branch")
                           and i["recipient"]==("/root/branch" if level else "/root") for i in mail)
            answer=message("done-"+str(level),item=f"r{n}")
        return sse([answer],n)
    with Api(respond) as api:
        api.run(binary,"exec","-m","gpt-6.3-astra","Use a subagent and a nested subagent",timeout=35)
        assert set(observed)=={0,1,2}
        for level in (1,2):
            meta=observed[level][2]
            parent=observed[level-1][2]
            assert meta["x-openai-subagent"]=="collab_spawn"
            assert meta["x-codex-parent-thread-id"]==parent["thread_id"]
            assert meta["parent_turn_id"]==parent["turn_id"]
            assert meta["root_turn_id"]==observed[0][2]["turn_id"]
        return [observed[i][:2] for i in range(3)]


class Delegation(unittest.TestCase):
    def test_model_tool_modes_and_role_templates(self):
        for model,effort in [("gpt-5.5","low"),("gpt-5.6-luna","medium"),("gpt-5.6-sol","low"),
                             ("gpt-6-astra","low"),("gpt-6.3-astra","low"),("gpt-6.3-astra","ultra")]:
            with self.subTest(model=model,effort=effort):
                expected=catalog(REFERENCE, model, effort)
                self.assertEqual(catalog(BIN, model, effort),expected)

    def test_nested_task_tree(self):
        self.assertEqual(tree(BIN), tree(REFERENCE))

    def test_slot_limit_and_release(self):
        # Hold three children open. A fourth cannot take a slot until one
        # finishes. The root's slot is included in the default v2 limit of 4.
        release=threading.Event()
        rest=threading.Event()
        entered=threading.Event()
        initial=threading.Event()
        root=0
        children=[]
        def respond(req,n):
            nonlocal root
            if req["client_metadata"].get("x-openai-subagent")=="collab_spawn":
                name=next(i["recipient"] for i in req["input"] if i["type"]=="agent_message")
                children.append(name)
                if len(children)==3:
                    initial.set()
                if name=="/root/d":
                    entered.set()
                (release if name=="/root/a" else rest).wait(10)
                return sse([message("child-"+name,item=f"reply{n}")],n)
            root+=1
            results={i.get("call_id"):i.get("output") for i in req["input"] if "output" in i}
            if root<=4 or root==6:
                name="abcd"[root-1] if root<=4 else "d"
                value=tool("spawn_agent",f"try{root}",task_name=name,fork_turns="none",message="report")
            elif root==5:
                assert "agent limit reached" in results["try4"]
                assert initial.wait(5)
                release.set()
                value=tool("wait_agent","wait-a",timeout_ms=10000)
            else:
                assert json.loads(results["try6"])["task_name"]=="/root/d"
                assert entered.wait(5)
                rest.set()
                value=message("finished",item=f"root{root}")
            return sse([value],n)
        try:
            with Api(respond) as api:
                api.run(BIN,"exec","-m","gpt-6.3-astra","use four subagents",timeout=25)
                self.assertEqual(sorted(children),["/root/"+c for c in "abcd"])
        finally:
            release.set()
            rest.set()

    def test_v1_code_mode_nested_tools(self):
        def run(binary):
            def respond(req,n):
                if req["client_metadata"].get("x-openai-subagent")=="collab_spawn":
                    return sse([message("nested result")],n)
                if n==1:
                    value=code("const child=await tools.multi_agent_v1__spawn_agent({message:'report'});"
                               "const r=await tools.multi_agent_v1__wait_agent({targets:[child.agent_id],timeout_ms:10000});"
                               "text(r.status[child.agent_id]);", "call")
                else:
                    value=message("ok",item=f"reply{n}")
                return sse([value],n)
            with Api(respond) as api:
                api.run(binary,"exec","-m","gpt-5.6-luna","use one subagent",timeout=30)
                out=next(i["output"] for r in api.requests for i in r["input"]
                         if i.get("call_id")=="call" and "output" in i)
                return out[-1]["text"]
        expected=run(REFERENCE)
        self.assertIn("nested result",expected)
        self.assertEqual(run(BIN),expected)

    def test_configuration(self):
        for config in ["[agents]\nmax_concurrent_threads_per_session=5\n",
                       "[agents]\nenabled=false\n",
                       '[features.multi_agent_v2]\nenabled=true\nroot_agent_usage_hint_text="Custom role"\n'
                       'multi_agent_mode_hint_text="Custom mode"\nwait_agent_enabled=false\n']:
            with self.subTest(config=config):
                expected=catalog(REFERENCE,"gpt-6.3-astra",config=config)
                self.assertEqual(catalog(BIN,"gpt-6.3-astra",config=config),expected)


if __name__=="__main__":
    unittest.main(verbosity=2)
