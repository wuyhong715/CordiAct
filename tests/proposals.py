"""Proposed plan streams, final text, persistence and terminal rendering."""
import unittest
from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, message, sse
from tui import Tty

MODE = dict(mode="plan", settings=dict(model="gpt-5.5",reasoning_effort=None,developer_instructions=None))
BLOCK = "<proposed_plan>\n# 方案\n- Do A.\n</proposed_plan>"
TEXTS = [BLOCK, "Intro!\n"+BLOCK+"\nAfter", "Start <proposed_plan>inline</proposed_plan>",
         BLOCK[:-5], BLOCK+"\n"+BLOCK.replace("Do A.","Do B."), "\n"+BLOCK+"\n"]


def sequence(binary):
    with Api(lambda _,n:sse([message(TEXTS[n-1],item=f"reply{n}")],n)) as api,Editor(api,binary) as e:
        e.initialize(experimental=True)
        tid=e.start()
        results=[]
        for _ in TEXTS:
            start=len(e.frames)
            turn=e.turn(tid,collaborationMode=MODE)
            e.complete()
            frames=[]
            plans=set()
            for f in e.frames[start:]:
                method=f.get("method","")
                params=f.get("params",{})
                item=params.get("item",{})
                if item.get("type") in ("agentMessage","plan"):
                    if item["type"]=="plan":
                        plans.add(item["id"])
                    frames.append((method,item["type"],item["text"],item.get("phase")))
                elif method in ("item/plan/delta","item/agentMessage/delta"):
                    assert (params["threadId"],params["turnId"])==(tid,turn)
                    if method=="item/plan/delta":
                        assert params["itemId"] in plans
                    frames.append((method,params["delta"]))
            assert len(plans)<=1
            results.append(frames)
        return results


class Proposals(unittest.TestCase):
    def test_stream_order_and_completed_items_match_release(self):
        expected=sequence(REFERENCE)
        self.assertEqual([i[0] for i in expected[0]],["item/started","item/plan/delta","item/completed"])
        self.assertIn("Do B.",expected[4][-1][2])
        self.assertEqual(sequence(BIN),expected)

    def test_completion_only_and_nonplan_mode_and_reload(self):
        def no_delta(_,n):
            for row in sse([message(BLOCK,item=f"reply{n}")],n):
                if row["type"]!="response.output_text.delta":
                    yield row
        with Api(no_delta) as api:
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.start()
                e.turn(tid,collaborationMode=MODE)
                e.complete()
                e.turn(tid,collaborationMode={**MODE,"mode":"default"})
                e.complete()
                self.assertTrue(any(c.get("text")==BLOCK for item in api.requests[1]["input"]
                                    for c in item.get("content",[])))
            with Editor(api) as e:
                e.initialize()
                saved=e.call("thread/read",threadId=tid,includeTurns=True)["thread"]["turns"]
                first,second=[t["items"][-1] for t in saved]
                self.assertEqual((first["type"],first["text"]),("plan","# 方案\n- Do A.\n"))
                self.assertEqual((second["type"],second["text"]),("agentMessage",BLOCK))

    def test_terminal_and_replay_keep_prose_separate(self):
        with Api(lambda r,n:sse([message(BLOCK)],n)) as api:
            for args in [[],["resume","--last"]]:
                with Tty(api,*args) as ui:
                    if not args:
                        ui.expect("开始编程对话")
                        ui.send("/plan please\r")
                    ui.expect("拟议方案")
                    ui.expect("Do A.")
                    if not args: ui.expect("规划模式")
                    self.assertNotIn(b"<proposed_plan>",ui.raw)
                    ui.exit()


if __name__=="__main__":
    unittest.main(verbosity=2)
