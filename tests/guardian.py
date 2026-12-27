"""Synchronous automatic review against the pinned Codex and a loopback model."""
import json
import time
import unittest
from app_server import Editor
from parity import BIN, PATCH, REFERENCE
from permissions import cmd, reply, request, sequence
from responses import Api, message, patch, sse, check_headers


def ask(key="run", command="printf hi"):
    return cmd(key,command,sandbox_permissions="require_escalated",justification="test output")


def verdict(allow=True):
    return message(json.dumps({"outcome":"allow" if allow else "deny", "risk_level":"low" if allow else "high",
                               "user_authorization":"high","rationale":"fixture verdict"}), item="assessment")


def result(binary, allow):
    with Api(sequence(ask(), verdict(allow), message("done"))) as api, Editor(api,binary) as e:
        e.initialize()
        tid = e.start(approvalPolicy="on-request", approvalsReviewer="auto_review")
        turn = e.turn(tid,"print hi")
        e.complete()
        assert len(api.requests)==3
        primary, review, followup = api.requests
        assert primary["prompt_cache_key"] != review["prompt_cache_key"]
        assert review["prompt_cache_key"] == "guardian:"+tid
        assert review["client_metadata"]["session_id"] == tid
        for hdr, body in zip(api.headers, api.requests, strict=True):
            check_headers(hdr, body)
        assert review["client_metadata"]["x-openai-subagent"]=="guardian"
        assert review["client_metadata"]["parent_turn_id"]==turn
        assert review["client_metadata"]["thread_id"]!=tid
        assert "print hi" in json.dumps(review["input"][-1])
        assert "printf hi" in json.dumps(review["input"][-1])
        events=[f["params"] for f in e.frames if f.get("method","").startswith("item/autoApprovalReview/")]
        assert len(events)==2 and events[0]["reviewId"]==events[1]["reviewId"]
        assert events[0]["review"]["status"]=="inProgress"
        assert events[-1]["review"]["status"]==("approved" if allow else "denied"),events
        output=reply(api,"run")["output"]
        if allow:
            assert "Process exited with code 0" in output
        else:
            assert "fixture verdict" in output
        assert "You are judging one planned" not in json.dumps(followup)
        return ([review[k] for k in ["model","tools","tool_choice","reasoning","store","include","text"]],
                [r["content"] for r in review["input"][:2]],events[-1]["review"],events[-1]["action"]["type"])


class Guardian(unittest.TestCase):
    def test_compare_release(self):
        for allow in (True, False):
            with self.subTest(allow=allow):
                self.assertEqual(result(BIN,allow),result(REFERENCE,allow))

    def test_read_only_inspection_and_separate_history(self):
        probe = cmd("inspect", "cat input; printf nope > probe")
        with Api(sequence(ask(command="printf approved > result"), probe, verdict(), message("done"))) as api:
            (api.ws/"input").write_text("local-marker")
            proc=api.run(BIN,"exec","--approve-for-me","--json","produce result")
            self.assertIn("已批准",proc.stderr)
            self.assertEqual((api.ws/"result").read_text(),"approved")
            self.assertFalse((api.ws/"probe").exists())
            seen=next(it["output"] for it in api.requests[2]["input"] if it.get("call_id")=="inspect"
                      and it["type"]=="function_call_output")
            self.assertIn("local-marker",seen)
            self.assertNotIn("local-marker", json.dumps(api.requests[-1]))
            logs=list((api.codex/"sessions").rglob("*.jsonl"))
            self.assertEqual(len(logs),1)
            self.assertNotIn("local-marker",logs[0].read_text())

    def test_invalid_incomplete_and_unsupported(self):
        bad = [message("OK"), message('{"outcome":"allow","risk_level":"n/a"}'),
               message('{"outcome":"allow"}',"commentary"), patch(PATCH)]
        for value in bad:
            with self.subTest(reply=value.get("type")), Api(sequence(ask(command="printf no > ran"),
                      value, message("done"))) as api:
                api.run(BIN,"exec","--not-so-yolo","--json","inspect")
                self.assertFalse((api.ws/"ran").exists())
                self.assertFalse((api.ws/"note.txt").exists())
                self.assertIn("No valid",reply(api,"run")["output"])

    def test_never_and_explicit_user_still_win(self):
        with Api(sequence(ask(command="printf no > ran"),message("done"))) as api:
            api.run(BIN,"exec","-a","never","-c",'approvals_reviewer="auto_review"',"inspect")
            self.assertFalse((api.ws/"ran").exists())
            self.assertEqual(len(api.requests),2)
        with Api(sequence(cmd("protected","printf test"),message("done"))) as api:
            (api.codex/"rules").mkdir()
            (api.codex/"rules/default.rules").write_text('prefix_rule(pattern=["printf"],decision="forbidden")\n')
            api.run(BIN,"exec","--approve-for-me","inspect")
            self.assertEqual(len(api.requests),2)
            self.assertNotIn("Process exited with code 0",reply(api,"protected")["output"])

        with Api(sequence(ask(),message("done"))) as api, Editor(api,opts=("--approve-for-me",)) as e:
            e.initialize()
            tid=e.start(approvalPolicy="on-request",approvalsReviewer="user")
            e.turn(tid)
            req=e.wait("item/commandExecution/requestApproval")
            e.send({"id":req["id"],"result":{"decision":"decline"}})
            e.complete()
            self.assertEqual(len(api.requests),2)
            self.assertFalse(any(f.get("method","").startswith("item/autoApprovalReview/") for f in e.frames))

    def test_timeout(self):
        def model(_,n):
            if n==2:
                time.sleep(0.65)
            return sse([[ask(command="printf no > ran")],[verdict()],[message("done")]][n-1],n)
        with Api(model) as api, Editor(api,opts=("-c","auto_review.timeout_ms=180")) as e:
            e.initialize()
            tid=e.start(approvalPolicy="on-request",approvalsReviewer="guardian_subagent")
            e.turn(tid)
            done=e.wait("item/autoApprovalReview/completed")
            self.assertEqual(done["params"]["review"]["status"],"timedOut")
            e.complete()
            self.assertFalse((api.ws/"ran").exists())

    def test_denials_stop_turn(self):
        items=[]
        for i in range(3):
            items += [ask(f"run{i}"),verdict(False)]
        with Api(sequence(*items)) as api:
            p=api.run(BIN,"exec","--approve-for-me","--json","inspect",check=False)
            self.assertNotEqual(p.returncode,0)
            self.assertIn("repeated denials",p.stdout)
            self.assertEqual(len(api.requests),6)

    def test_patch_and_permission_review(self):
        with Api(sequence(patch(PATCH),verdict(False),request("out"),verdict(),message("done"))) as api, Editor(api) as e:
            (api.ws/"out").mkdir()
            e.initialize()
            tid=e.start(approvalPolicy="on-request",approvalsReviewer="auto_review",
                        config={"features.request_permissions_tool":True})
            e.turn(tid)
            e.complete()
            self.assertFalse((api.ws/"note.txt").exists())
            self.assertIn("+Hello",json.dumps(api.requests[1]))
            reviewed=[f["params"]["action"]["type"] for f in e.frames
                      if f.get("method")=="item/autoApprovalReview/completed"]
            self.assertEqual(reviewed,["applyPatch","requestPermissions"])
            granted=json.loads(reply(api,"grant")["output"])
            self.assertEqual(granted["scope"],"turn")
            self.assertEqual(granted["permissions"]["file_system"]["write"],[str(api.ws/"out")])


if __name__ == "__main__":
    unittest.main(verbosity=2)
