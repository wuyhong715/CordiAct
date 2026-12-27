"""Proposed plan streams, final text, persistence and terminal rendering."""
import json
import unittest
from app_server import Editor, content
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


PREPARE = "thread/prepareApprovedPlan"


def plans(request):
    result = []
    for item in request["input"]:
        if item.get("name") != "proposed_plan":
            continue
        fields = dict(item)
        assert fields.pop("id").startswith("fco_")
        assert fields == dict(type="function_call_output", name="proposed_plan",
                              namespace="agent", output=fields["output"])
        result.append(fields["output"])
    return result


def handoff(binary):
    with Api(lambda _, n: sse([message("ok", item=f"reply{n}")], n)) as api, Editor(api, binary) as e:
        e.initialize(experimental=True)
        tid = e.start(model="custom-model")
        path = api.ws / "方案.md"
        path.write_text("test")
        link = api.ws / "linked.md"
        link.symlink_to(path)
        def prepare(md, target=None, error=None):
            return e.call(PREPARE, threadId=tid, markdown=md,
                          attachmentPath=str(target) if target else None, expected_error=error)
        prepare(" ", error=-32600)
        prepare("test", "relative", -32602)
        prepare("t"*40001, error=-32600)
        assert prepare("test", path) == {"prompt":f"Read the approved plan at {path} and implement it."}
        prompt = {"prompt":"Implement the plan."}
        assert prepare("test", link) == prompt
        path.write_text("HIDE")
        assert prepare("safe", path) == prompt
        path.unlink()
        assert prepare("missing", path) == prompt
        large = "x"*9999 + "💡"*2505
        assert prepare(large) == prompt
        assert not api.requests
        e.turn(tid, prompt["prompt"])
        e.complete()
        assert "HIDE" not in json.dumps(api.requests)
        outputs = plans(api.requests[0])
        assert outputs[:3] == ["test", "safe", "missing"]
        assert "".join(outputs[3:]) == large
        tid = e.start(environments=[])
        path.write_text("test")
        assert prepare("test", path) == prompt
        e.turn(tid, prompt["prompt"])
        e.complete()
        assert plans(api.requests[1]) == ["test"]
        return [len(o.encode()) for o in outputs]


class Proposals(unittest.TestCase):
    def test_prepare_plan_matches_release(self):
        expected = handoff(REFERENCE)
        self.assertEqual(expected, [4, 4, 7, 9999, 10000, 20])
        self.assertEqual(handoff(BIN), expected)

    def test_handoff_before_first_turn_survives_restart(self):
        with Api(lambda _,n:sse([message("done")],n)) as api:
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid = e.start()
                result = e.call(PREPARE, threadId=tid, markdown="# Test\n实施")
            with Editor(api) as e:
                e.initialize()
                e.call("thread/resume", threadId=tid)
                e.call(PREPARE, threadId=tid, markdown="no", expected_error=-32600)
                e.turn(tid, result["prompt"])
                e.complete()
                self.assertEqual(plans(api.requests[0]), ["# Test\n实施"])

    def test_limit_counts_scalars_across_text_parts(self):
        for binary in (REFERENCE, BIN):
            with Api(lambda _,n:500) as api, Editor(api, binary) as e:
                e.initialize(experimental=True)
                tid = e.start()
                value = "a" * (1 << 20)
                for method, params in [(PREPARE, dict(markdown=value+"💡")),
                                       ("turn/start", dict(input=content(value)+content("💡")))]:
                    error = e.call(method, threadId=tid, expected_error=-32602, **params)
                    self.assertEqual(error["data"], {"input_error_code":"input_too_large",
                            "max_chars":1 << 20, "actual_chars":(1 << 20)+1})
                self.assertFalse(api.requests)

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
