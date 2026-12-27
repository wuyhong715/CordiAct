"""Review prompt, isolated tools, rendering and event parity with rust-v0.180.0."""
import json
import subprocess
import threading
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, message, function, sse


def result():
    return json.dumps({
        "findings": [{
            "title":"[P1] Restore the check",
            "body":"The old branch created a new key.\nIt is missing now.",
            "confidence_score":0.94, "priority":1,
            "code_location":{"absolute_file_path":"/repo/src/lib.rs","line_range":{"start":17,"end":21}},
        }],
        "overall_correctness":"patch is incorrect",
        "overall_explanation":"A guard was removed.",
        "overall_confidence_score":0.95,
    })


def answer(req,n):
    return sse([message(result())],n)


def compare(binary):
    with Api(answer) as api, Editor(api,binary) as e:
        e.initialize()
        tid=e.start()
        response=e.call("review/start",threadId=tid,target={"type":"uncommittedChanges"})
        assert response["reviewThreadId"]==tid
        tid2=response["turn"]["id"]
        assert response["turn"]["items"][0]["id"]==tid2
        assert response["turn"]["itemsView"]=="notLoaded"
        completed=e.complete()
        assert completed["id"]==tid2
        summary=completed["items"][-1]["text"]
        req=api.requests[0]
        metadata=req["client_metadata"]
        assert metadata["x-openai-subagent"]=="review"
        assert metadata["x-codex-parent-thread-id"]==tid
        assert metadata["parent_turn_id"]==tid2
        assert metadata["thread_id"]!=tid
        assert req["prompt_cache_key"]==tid
        events=[f["params"]["item"] for f in e.frames if f.get("method")=="item/completed"]
        visible=[(i["type"],i.get("review")) for i in events]
        assert not any(f.get("method")=="item/agentMessage/delta" for f in e.frames)
        assert [i[0] for i in visible]==["enteredReviewMode","userMessage","exitedReviewMode","agentMessage"]
        assert "/repo/src/lib.rs:17-21" in summary
        assert "overall_explanation" not in summary
        assert visible[2][1]==summary
        return (summary,visible,response["turn"]["items"][0]["content"],
                {k:req[k] for k in ["tools","text","parallel_tool_calls","include","reasoning","model"]},
                req["input"][0]["content"],req["input"][-1]["content"])


def cli(binary,*args):
    with Api(answer) as api:
        proc=api.run(binary,"exec","review","--json",*args)
        events=[json.loads(s) for s in proc.stdout.splitlines()]
        assert events.pop(0)["type"]=="thread.started"
        return (events,api.requests[0]["input"][-1]["content"])


class Reviews(unittest.TestCase):
    def test_editor_rubric_output_and_event_parity(self):
        self.assertEqual(compare(BIN),compare(REFERENCE))

    def test_cli_jsonl_commit_and_custom(self):
        for args in [("--commit","bbbbbbbbbb","--title","example title"), ("check my changes",)]:
            with self.subTest(args=args):
                self.assertEqual(cli(BIN,*args),cli(REFERENCE,*args))

    def test_real_merge_base_and_invalid_target(self):
        with Api(answer) as api:
            def git(*args):
                return subprocess.check_output(["git",*args],cwd=api.ws,env=api.env,text=True).strip()
            git("-c","user.name=Test","-c","user.email=test@example.invalid","commit","-q","--allow-empty","-m","empty")
            git("branch","review-base")
            sha=git("rev-parse","HEAD")
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                for target in [dict(type="baseBranch",branch=" "),dict(type="custom",instructions=" "),
                               dict(type="commit",sha=""),dict(type="missing")]:
                    e.call("review/start",threadId=tid,target=target,expected_error=-32602)
                target=dict(type="baseBranch",branch="review-base")
                e.call("review/start",threadId=tid,target=target,delivery="detached",expected_error=-32602)
                self.assertFalse(api.requests)
                e.call("review/start",threadId=tid,target=target)
                e.complete()
                self.assertIn("git diff "+sha,api.requests[0]["input"][-1]["content"][0]["text"])

    def test_no_leak_of_tool_transcript_or_unrelated_history(self):
        def respond(req,n):
            out={1:message("parent-message-marker"),
                 2:function("exec_command","inspect",cmd="cat note"),
                 3:message("```json\n"+result()+"\n```"),
                 4:message("continued")}
            return sse([out[n]],n)
        with Api(respond) as api, Editor(api) as e:
            (api.ws/"note").write_text("review-private-marker")
            e.initialize()
            tid=e.start()
            e.turn(tid,"parent-input-marker")
            e.complete()
            e.call("review/start",threadId=tid,target=dict(type="custom",instructions="inspect note"))
            review=e.complete()
            self.assertIn("Restore the check",review["items"][0]["text"])
            self.assertNotIn("parent-input-marker",json.dumps(api.requests[1]))
            self.assertNotIn("parent-message-marker",json.dumps(api.requests[1]))
            self.assertIn("review-private-marker",json.dumps(api.requests[2]))
            e.call("thread/unsubscribe",threadId=tid)
            e.call("thread/resume",threadId=tid)
            e.turn(tid,"fix the finding")
            e.complete()
            history=json.dumps(api.requests[-1]["input"])
            self.assertIn("parent-input-marker",history)
            self.assertIn("<action>review</action>",history)
            self.assertIn("Restore the check",history)
            self.assertNotIn("review-private-marker",history)
            self.assertNotIn("overall_correctness",history)
            self.assertEqual(len(list((api.codex/"sessions").rglob("*.jsonl"))),1)

    def test_configured_review_model_does_not_change_parent(self):
        with Api(answer) as api:
            config=api.codex/"config.toml"
            config.write_text('review_model="gpt-5.4"\n'+config.read_text())
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                e.call("review/start",threadId=tid,target={"type":"uncommittedChanges"})
                e.complete()
                e.turn(tid,"continue")
                e.complete()
                self.assertEqual([r["model"] for r in api.requests],["gpt-5.4","gpt-5.5"])
                self.assertNotIn("x-openai-subagent",api.requests[1]["client_metadata"])

    def test_interruption_then_plain_text(self):
        gate=threading.Event()
        def model(req,n):
            if n==1: gate.wait(8)
            return sse([message("plain review")],n)
        with Api(model) as api, Editor(api) as e:
            e.initialize()
            tid=e.start()
            target=dict(type="uncommittedChanges")
            rid=e.call("review/start",threadId=tid,target=target)["turn"]["id"]
            try:
                e.wait("turn/started")
                e.call("turn/interrupt",threadId=tid,turnId=rid)
                e.complete("interrupted")
            finally:
                gate.set()
            e.call("review/start",threadId=tid,target=target)
            self.assertEqual(e.complete()["items"][0]["text"],"plain review")
            e.turn(tid,"continue")
            e.complete()
            self.assertIn("User initiated a review task, but was interrupted",json.dumps(api.requests[-1]))


if __name__ == "__main__":
    unittest.main(verbosity=2)
