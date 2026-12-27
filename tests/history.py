"""Run history mutations against local stdio, including a Codex 0.180.0 oracle."""
import json
from pathlib import Path
import threading
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, function, message, sse


def model(req,n):
    return sse([message("reply "+str(n),item="answer"+str(n))],n)


def trace(binary):
    with Api(model) as api,Editor(api,binary) as e:
        e.initialize()
        tid=e.start()
        turns=[]
        for value in ["first","second","third"]:
            turns.append(e.turn(tid,value))
            e.complete()
        e.call("thread/name/set",threadId=tid,name="CLI notes")
        thread=e.call("thread/read",threadId=tid)["thread"]
        items=e.call("thread/items/list",threadId=tid,limit=3)
        types=[r["item"]["type"] for r in items["data"]]
        page=e.call("thread/turns/list",threadId=tid,limit=2)
        order=[(turns.index(r["id"]),r["itemsView"]) for r in page["data"]]
        reset=e.call("thread/revert",threadId=tid,beforeTurnId=turns[1])
        kept=e.call("thread/turns/list",threadId=tid,cursor=reset["turnsBackwardsCursor"])
        last=e.call("thread/items/list",threadId=tid,sortDirection="desc",
                    cursor=reset["itemsBackwardsCursor"])
        e.call("thread/archive",threadId=tid)
        restored=e.call("thread/unarchive",threadId=tid)["thread"]
        events=[r["method"] for r in e.frames if r.get("method") in
                ("thread/name/updated","thread/reverted","thread/archived")]
        return (thread["name"],thread["historyMode"],types,order,
                reset["thread"]["turns"],[turns.index(t["id"]) for t in kept["data"]],
                [entry["item"]["type"] for entry in last["data"]],restored["name"],events)


class History(unittest.TestCase):
    def test_cli_history_replays_only_public_summaries_and_completed_activity(self):
        def fixture(req,n):
            item=dict(type="reasoning",id="rs_1",encrypted_content="private-opaque",
                      content=[dict(type="reasoning_text",text="private-part")],
                      summary=[dict(type="summary_text",text="public-summary")])
            if n==1:
                return sse([item,function("exec_command","cmd",cmd="printf from-shell")],n)
            return model(req,n)
        with Api(fixture) as api:
            runs=api.run(BIN,"exec","--json","-m","gpt-5.4","hello")
            tid=json.loads(runs.stdout.splitlines()[0])["thread_id"]
            with Editor(api) as e:
                e.initialize()
                result=e.call("thread/read",threadId=tid,includeTurns=True)
                items=result["thread"]["turns"][0]["items"]
                self.assertEqual([row["type"] for row in items],[
                    "userMessage","reasoning","commandExecution","agentMessage"])
                self.assertEqual(items[1]["summary"],["public-summary"])
                self.assertEqual(items[1]["content"],[])
                self.assertEqual(items[2]["id"],"cmd")
                self.assertEqual(items[2]["aggregatedOutput"],"from-shell")
                self.assertEqual(items[2]["cwd"],str(api.ws))
                self.assertNotIn("private-",json.dumps(items))
                e.call("thread/resume",threadId=tid)
                self.assertEqual(e.call("thread/read",threadId=tid,includeTurns=True)["thread"]["turns"][0]["items"],items)

    def test_official_revert_archive_and_name(self):
        self.assertEqual(trace(BIN),trace(REFERENCE))

    def test_revert_keeps_lock_files_and_prior_context_on_cold_reload(self):
        with Api(model) as api:
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                first=e.turn(tid,"keep original")
                e.complete()
                lost=e.turn(tid,"discard private suffix")
                e.complete()
                path=Path(e.call("thread/read",threadId=tid)["thread"]["path"])
                (api.ws/"file.txt").write_text("untouched")
                e.call("thread/name/set",threadId=tid,name="history")
                e.call("thread/revert",threadId=tid,beforeTurnId=lost)
                self.assertNotIn("discard private suffix",path.read_text())
                self.assertEqual((api.ws/"file.txt").read_text(),"untouched")
                conflict=api.run(BIN,"exec","resume",tid,"test",check=False)
                self.assertNotEqual(conflict.returncode,0)
                self.assertIn("in use",conflict.stderr)
                self.assertEqual(list(path.parent.glob(".rewrite-*")),[])
                fork=e.call("thread/fork",threadId=tid)["thread"]
                self.assertEqual(fork["forkedFromId"],tid)
            with Editor(api) as e:
                e.initialize()
                resumed=e.call("thread/resume",threadId=tid)["thread"]
                self.assertEqual((resumed["name"],[t["id"] for t in resumed["turns"]]),("history",[first]))
                e.turn(tid,"fresh prompt")
                e.complete()
                request=json.dumps(api.requests[-1]["input"])
                self.assertIn("keep original",request)
                self.assertNotIn("discard private suffix",request)
                e.call("thread/resume",threadId=fork["id"])
                e.call("thread/revert",threadId=fork["id"],beforeTurnId=first)
                e.turn(fork["id"],"fork only")
                e.complete()
                self.assertNotIn("keep original",json.dumps(api.requests[-1]))
                self.assertEqual(e.call("thread/read",threadId=fork["id"])["thread"]["preview"],"fork only")
                self.assertEqual(e.call("thread/read",threadId=tid)["thread"]["preview"],"keep original")

    def test_archive_inactive_and_anchor_pagination(self):
        with Api(model) as api,Editor(api) as e:
            e.initialize()
            tid=e.start()
            turn=e.turn(tid,"archive")
            e.complete()
            a=e.call("thread/items/list",threadId=tid,turnId=turn,limit=1)
            anchor=dict(type="item",itemId=a["data"][0]["item"]["id"])
            b=e.call("thread/items/list",threadId=tid,turnId=turn,cursor=anchor)
            self.assertEqual(b["data"][0]["item"]["type"],"agentMessage")
            e.turn(tid,"after page")
            e.complete()
            c=e.call("thread/items/list",threadId=tid,turnId=turn,cursor=a["nextCursor"])
            self.assertEqual(c["data"],b["data"])
            p=e.call("thread/turns/list",threadId=tid,itemsView="notLoaded")
            self.assertTrue(all(not row["items"] for row in p["data"]))
            e.call("thread/unsubscribe",threadId=tid)
            e.call("thread/name/set",threadId=tid,name="old CLI")
            e.call("thread/archive",threadId=tid)
            self.assertEqual(e.call("thread/list")["data"],[])
            self.assertEqual(e.call("thread/list",archived=True,searchTerm="CLI")["data"][0]["name"],"old CLI")
            e.call("thread/unarchive",threadId=tid)
            self.assertEqual(e.call("thread/list",archived=True)["data"],[])
            self.assertEqual(len(e.call("thread/resume",threadId=tid)["thread"]["turns"]),2)

    def test_revert_interrupts_active_turn_without_replaying_it(self):
        started=threading.Event()
        gate=threading.Event()
        def pending(req,n):
            if n==2:
                started.set()
                gate.wait(timeout=12)
            return model(req,n)
        with Api(pending) as api, Editor(api) as e:
            e.initialize()
            tid=e.start()
            keep=e.turn(tid,"first task")
            e.complete()
            active=e.turn(tid,"cancel this")
            try:
                self.assertTrue(started.wait(timeout=8))
                e.call("thread/revert",threadId=tid,beforeTurnId=active)
            finally:
                gate.set()
            result=e.call("thread/read",threadId=tid,includeTurns=True)["thread"]
            self.assertEqual([t["id"] for t in result["turns"]],[keep])
            self.assertTrue(any(r["params"]["turn"]["status"]=="interrupted" for r in e.frames
                                if r.get("method")=="turn/completed"))
            e.turn(tid,"next")
            e.complete()
            self.assertNotIn("cancel this",json.dumps(api.requests[-1]))

    def test_invalid_id_and_ephemeral_do_not_drop_context(self):
        with Api(model) as api, Editor(api) as e:
            e.initialize()
            for ephemeral in (True,False):
                tid=e.start(ephemeral=ephemeral)
                turn=e.turn(tid,"unique evidence")
                e.complete()
                e.call("thread/revert",threadId=tid,beforeTurnId=turn if ephemeral else "missing",
                       expected_error=-32600 if ephemeral else -32602)
                self.assertEqual(e.call("thread/turns/list",threadId=tid)["data"][0]["id"],turn)


if __name__ == "__main__":
    unittest.main(verbosity=2)
