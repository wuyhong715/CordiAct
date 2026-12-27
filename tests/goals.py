"""Compare goal creation, explicit completion and continuation across turns."""
import json
import unittest
from parity import BIN, REFERENCE
from responses import Api, function, message, sse


def goal(name, key, **kwargs):
    return {**function(name,key,**kwargs),"namespace":"goals"}


def capture(binary, automatic):
    def fixture(_req,n):
        steps = [
            goal("get_goal","before"),
            goal("create_goal","start",objective="find the file",token_budget=5000),
            message("work in progress",item="progress") if automatic else goal("get_goal","get"),
            goal("update_goal","stop",status="complete"),
            {**function("request_user_input","question",questions=[
                dict(header="Choice",id="theme",question="Theme?",options=[
                     dict(label="Dark",description="dark"),dict(label="Light",description="light")])]),
                "namespace":"message_user"},
            message("done"),
        ]
        if n>len(steps):
            raise AssertionError("unexpected continuation")
        return sse([steps[n-1]],n)

    with Api(fixture) as api:
        result=api.run(binary,"exec","--json","--no-subagents","Create a goal, then complete it")
        assert len(api.requests)==6
        rows=[json.loads(line) for line in result.stdout.splitlines()]
        events=[r.get("item",{}).get("tool",r["type"]) for r in rows]
        assert events.count("turn.started")==1+int(automatic)
        receipts={}
        for it in api.requests[-1]["input"]:
            if it["type"]!="function_call_output":
                continue
            if it.get("name")=="goal_objective":
                assert it.get("namespace")=="agent"
                receipts["objective"]=it["output"]
            elif it["call_id"]=="question":
                receipts["question"]=it["output"]
            else:
                obj=json.loads(it["output"])
                g=obj.get("goal")
                if g:
                    assert g.pop("threadId")==rows[0]["thread_id"]
                    for key in ["createdAt","updatedAt","timeUsedSeconds"]:
                        assert isinstance(g.pop(key),int)
                    # The release can dispatch before or after the streaming usage
                    # event. Verify accounting independently of that scheduling.
                    assert g["tokensUsed"]>=0
                    assert obj.pop("remainingTokens")==5000-g.pop("tokensUsed")
                receipts[it["call_id"]]=obj
        assert receipts["objective"]=="find the file"
        assert receipts["stop"]["goal"]["status"]=="complete"
        assert receipts["stop"]["completionBudgetReport"]
        if automatic:
            assert "Continue working toward the active thread goal" in json.dumps(api.requests[3]["input"])
        return events,receipts


class Goals(unittest.TestCase):
    def test_completion(self):
        self.assertEqual(capture(REFERENCE,False),capture(BIN,False))

    def test_continue(self):
        self.assertEqual(capture(REFERENCE,True),capture(BIN,True))

    def test_budget(self):
        steps=[[goal("create_goal","start",objective="test",token_budget=1)],
               [message("early",item="early")],[message("finish")]]
        with Api(lambda _,n:sse(steps[n-1],n)) as api:
            api.run(BIN,"exec","--json","--max-steps","4","Create a goal")
            self.assertEqual(len(api.requests),3)
            self.assertIn("budget_limited",json.dumps(api.requests[-1]["input"]))

    def test_no_reactivation_from_model(self):
        steps=[[goal("create_goal","start",objective="test")],
               [goal("update_goal","pause",status="paused")],
               [message("paused")],[goal("update_goal","resume",status="active")],
               [goal("get_goal","after")],[message("finished")]]
        with Api(lambda _,n:sse(steps[n-1],n)) as api:
            api.run(BIN,"exec","--json","Start, then pause")
            api.run(BIN,"exec","resume","--last","inspect")
            out=[e["output"] for e in api.requests[-1]["input"]
                 if "output" in e and e.get("call_id") in ["resume","after"]]
            self.assertIn("can only",out[0])
            self.assertEqual(json.loads(out[1])["goal"]["status"],"paused")

    def test_step_limit_applies_across_continuations(self):
        def fixture(_,n):
            return sse([goal("create_goal","start",objective="test") if n==1 else message("wait")],n)
        with Api(fixture) as api:
            p=api.run(BIN,"exec","--json","--max-steps","3","Start a goal",check=False)
            self.assertNotEqual(p.returncode,0)
            self.assertIn("--max-steps",p.stdout)
            self.assertEqual(len(api.requests),3)


if __name__=="__main__":
    unittest.main(verbosity=2)
