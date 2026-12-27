"""Compare nested editor events, identity, discovery and direct input to Codex."""
import json
import threading
import unittest

from app_server import Editor, content
from parity import BIN, REFERENCE, code
from responses import Api, function, message, sse
from tui import Tty


class Team:
    def __init__(self, v2, hold=False, approve=False):
        self.v2=v2
        self.approve=approve
        self.model="gpt-6.3-astra" if v2 else "gpt-5.5"
        self.parent=self.child=None
        self.steps=self.child_steps=0
        self.asked=threading.Event()
        self.working=threading.Event()
        self.release=threading.Event()
        if not hold:
            self.release.set()

    def __call__(self, req, n):
        tid=req["client_metadata"]["thread_id"]
        self.parent = self.parent or tid
        if tid!=self.parent:
            self.child=tid
            self.child_steps+=1
            self.working.set()
            assert self.asked.wait(8) and self.release.wait(12)
            if self.approve and self.child_steps==1:
                args=dict(cmd="pwd",sandbox_permissions="require_escalated",justification="child fixture")
                tool=(code("text(await tools.exec_command("+json.dumps(args)+"))","read") if self.v2
                      else function("exec_command","read",**args))
                return sse([tool],n)
            return sse([message("child result "+str(self.child_steps),item="response_"+str(n))],n)
        self.steps+=1
        if self.steps==1:
            args={"task_name":"inspector","fork_turns":"none"} if self.v2 else {}
            task=function("spawn_agent","spawn",message="Check the fixture",**args)
        elif self.steps==2:
            value=next(json.loads(i["output"]) for i in req["input"]
                       if i.get("call_id")=="spawn" and "output" in i)
            args={} if self.v2 else {"targets":[value["agent_id"]]}
            task=function("wait_agent","wait",timeout_ms=30000,**args)
            self.asked.set()
        else:
            return sse([message("all done")],n)
        task["namespace"]="collaboration" if self.v2 else "multi_agent_v1"
        return sse([task],n)


def trace(binary,v2):
    team=Team(v2)
    with Api(team) as api,Editor(api,binary) as e:
        e.initialize(experimental=True)
        root=e.start(model=team.model)
        rid=e.turn(root,"Delegate this")
        ends=[]
        while True:
            p=e.wait("turn/completed")["params"]
            assert p["turn"]["rootTurnId"]==rid
            ends.append("main" if p["threadId"]==root else "child")
            if p["threadId"]==root:
                break
        child=team.child
        assert child and child!=root and ends==["child","main"]
        assert set(e.call("thread/loaded/list")["data"])=={root,child}
        assert child not in [r["id"] for r in e.call("thread/list")["data"]]
        for kind in ["subAgent","subAgentThreadSpawn"]:
            found=e.call("thread/list",sourceKinds=[kind])["data"]
            assert [r["id"] for r in found]==([] if v2 else [child])
        th=e.call("thread/read",threadId=child,includeTurns=True)["thread"]
        meta=th["source"]["subAgent"]["thread_spawn"]
        assert th["id"]==child and th["sessionId"]==th["parentThreadId"]==meta["parent_thread_id"]==root
        assert th["agentNickname"]==meta["agent_nickname"] and th["agentNickname"]
        assert th["canAcceptDirectInput"]!=v2
        assert th["turns"][0]["items"][-1]["text"]=="child result 1"
        def events(tid):
            return [f["params"]["item"] for f in e.frames
                    if f.get("method")=="item/completed" and f["params"]["threadId"]==tid]
        parent=events(root)
        child_items=events(child)
        activities=[i for i in parent if i["type"]=="subAgentActivity"]
        if v2:
            assert [i["kind"] for i in activities]==["started","completed"]
            for item in activities:
                assert item["agentThreadId"]==child and item["agentPath"]=="/root/inspector"
            assert activities[0]["id"]=="spawn" and activities[0]["model"]==team.model
            e.call("turn/start",threadId=child,input=content("no"),expected_error=-32600)
            assert team.child_steps==1
        else:
            direct=e.turn(child,"follow up")
            result=e.wait("turn/completed")["params"]
            assert result["threadId"]==child and result["turn"]["rootTurnId"]==direct
            assert team.child_steps==2 and team.steps==3
            assert api.requests[-1]["input"][-1]["content"][0]["text"]=="follow up"
        return (
            th["threadSource"],th["status"],th["preview"],meta["depth"],meta["agent_path"],
            [i["type"] for i in child_items],
            sorted((i["type"],i.get("kind",""),i.get("tool","")) for i in parent),
            [i["type"] for i in th["turns"][0]["items"]],
        )


class Children(unittest.TestCase):
    def test_editor_subagent_threads(self):
        for v2 in (True,False):
            with self.subTest(v2=v2):
                self.assertEqual(trace(REFERENCE,v2),trace(BIN,v2))

    def test_terminal_live_children(self):
        team=Team(True,hold=True)
        with Api(team) as api,Tty(api,"-m",team.model) as ui:
            try:
                ui.expect("开始编程对话")
                ui.send("delegate\r")
                assert team.working.wait(6)
                ui.send("/agents\r")
                ui.expect("代理概览")
                ui.expect("/root/inspector")
                ui.expect("Check the fixture")
                ui.size(46,15)
                ui.expect("Esc 返回")
                team.release.set()
                ui.expect("child result 1")
                ui.send("q")
                ui.expect("all done")
                ui.idle()
                ui.send("/subagents\r")
                ui.expect("由父代理调度")
                ui.expect("child result 1")
                ui.send("\x1b")
                ui.expect("all done")
                ui.exit()
                self.assertEqual(team.steps,3)
            finally:
                team.release.set()

    def test_v1_direct_followup_keeps_input_out_of_root_chat(self):
        team=Team(False)
        with Api(team) as api,Tty(api,"-m",team.model) as ui:
            ui.expect("开始编程对话")
            ui.send("delegate\r")
            ui.expect("all done")
            ui.idle()
            ui.send("/subagents\r")
            ui.expect("f 跟进")
            ui.send("f")
            ui.expect("输入新任务")
            ui.send("More details\r")
            ui.expect("child result 2")
            ui.send("q")
            ui.expect("all done")
            ui.exit()
            self.assertEqual((team.child_steps,team.steps),(2,3))
            self.assertIn("More details", json.dumps(api.requests[-1]["input"]))
            self.assertEqual(api.requests[-1]["client_metadata"]["thread_id"],team.child)

    def test_approval_takes_focus_from_live_view(self):
        team=Team(True,hold=True,approve=True)
        with Api(team) as api,Tty(api,"-m",team.model,"-a","on-request") as ui:
            try:
                ui.expect("开始编程对话")
                ui.send("delegate\r")
                assert team.working.wait(6)
                ui.send("/subagents\r")
                ui.expect("/root/inspector")
                team.release.set()
                ui.expect("输入 yes")
                ui.send("\r")
                ui.expect("all done")
                ui.exit()
                self.assertEqual(team.child_steps,2)
            finally:
                team.release.set()


if __name__=="__main__":
    unittest.main(verbosity=2)
