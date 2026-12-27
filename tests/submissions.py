"""Compare persistent queue CRUD, auto-start, busy handling and deletion."""
import json
import threading
import unittest
from app_server import Editor, content
from parity import BIN, REFERENCE
from responses import Api, message, sse


def reply(_, n):
    return sse([message("ok", item="item_"+str(n))], n)


def saved(api, binary=BIN):
    raw=api.run(binary,"exec","--json","保存")
    return json.loads(raw.stdout.splitlines()[0])["thread_id"]


def user_ids(e):
    return [i["clientId"] for f in e.frames if f.get("method")=="item/completed"
            and (i:=f["params"]["item"])["type"]=="userMessage"]


def cold(binary):
    with Api(reply) as api:
        tid=saved(api,binary)
        with Editor(api,binary) as e:
            e.initialize(experimental=True)
            def call(op,**kw):
                return e.call("thread/queue/"+op,threadId=tid,**kw)
            def add(txt):
                return call("add",input=content(txt),clientUserMessageId="client-"+txt)["queuedSubmission"]
            a,b=add("A"),add("B")
            first=call("list",limit=1)
            assert first["data"]==[a] and first["nextCursor"]=="1"
            assert call("list",cursor="1",limit=1)==dict(data=[b],nextCursor=None)
            assert call("reorder",queuedSubmissionIds=[b["id"],a["id"]])=={}
            updated=call("update",queuedSubmissionId=b["id"],input=content("B2"),
                         responsesapiClientMetadata={"hello":"there"})["queuedSubmission"]
            updated2=call("update",queuedSubmissionId=b["id"],input=content("B2"),
                          responsesapiClientMetadata={})["queuedSubmission"]
            assert updated==updated2 and updated["id"]==b["id"]
            assert call("list")["data"]==[updated,a]
            first=call("delete",queuedSubmissionId=a["id"])
            again=call("delete",queuedSubmissionId=a["id"])
            call("start",expected_error=-32600)
            assert not any(f.get("method")=="thread/queue/changed" for f in e.frames)
            e.call("thread/resume",threadId=tid)
            e.wait("turn/completed")
            rows=call("list")
            changes=[f["params"] for f in e.frames if f.get("method")=="thread/queue/changed"]
            assert changes and all(v=={"threadId":tid} for v in changes)
            e.call("thread/delete",threadId=tid)
            return first,again,rows,user_ids(e),api.requests[-1]["input"][-1]["content"],len(changes)


def pending(binary):
    started=threading.Event()
    unblock=threading.Event()
    def respond(req,n):
        if n==1:
            started.set()
            unblock.wait(15)
        return reply(req,n)
    with Api(respond) as api, Editor(api,binary) as e:
        e.initialize(experimental=True)
        tid=e.start()
        e.call("turn/start",threadId=tid,input=content("first"))
        try:
            assert started.wait(8)
            for item in ["second","third"]:
                e.call("thread/queue/add",threadId=tid,input=content(item),clientUserMessageId=item)
            e.call("thread/queue/start",threadId=tid,expected_error=-32600)
            assert len(e.call("thread/queue/list",threadId=tid)["data"])==2
        finally:
            unblock.set()
        for _ in range(3):
            e.wait("turn/completed")
        return [r["input"][-1]["content"][0]["text"] for r in api.requests],user_ids(e)


class Queue(unittest.TestCase):
    def test_release_cold(self):
        self.assertEqual(cold(REFERENCE),cold(BIN))

    def test_release_busy(self):
        self.assertEqual(pending(REFERENCE),pending(BIN))

    def test_cli_editor_and_delete(self):
        with Api(reply) as api:
            tid=saved(api)
            with Editor(api) as e:
                e.initialize(experimental=True)
                e.call("thread/name/set",threadId=tid,name="Named")
                raw=api.run(BIN,"queue","--thread","Named","--message","next task")
                self.assertIn(tid,raw.stdout)
                self.assertEqual(len(api.requests),1)
                self.assertEqual(e.call("thread/queue/list",threadId=tid)["data"][0]["input"],content("next task"))
            api.run(BIN,"archive","Named")
            api.run(BIN,"unarchive","Named")
            for args in [[tid],["--force","Named"],["--force","--last"]]:
                self.assertNotEqual(api.run(BIN,"delete",*args,check=False).returncode,0)
                self.assertIn(tid,api.run(BIN,"sessions").stdout)
            with Editor(api) as e:
                e.initialize(experimental=True)
                e.call("thread/resume",threadId=tid)
                e.wait("turn/completed")
                self.assertNotEqual(api.run(BIN,"delete","--force",tid,check=False).returncode,0)
            api.run(BIN,"delete","--force",tid)
            self.assertEqual(api.run(BIN,"sessions","--json").stdout.strip(),"[]")

    def test_requires_experimental_and_durable_thread(self):
        with Api(reply) as api:
            tid=saved(api)
            with Editor(api) as e:
                e.initialize()
                e.call("thread/queue/list",threadId=tid,expected_error=-32600)
            with Editor(api) as e:
                e.initialize(experimental=True)
                e.call("thread/queue/list",threadId=e.start(ephemeral=True),expected_error=-32600)
                for i in range(100):
                    e.call("thread/queue/add",threadId=tid,input=content("task"),clientUserMessageId=str(i))
                e.call("thread/queue/add",threadId=tid,input=content("x"),clientUserMessageId="101",expected_error=-32600)
                self.assertEqual(len(e.call("thread/queue/list",threadId=tid)["data"]),100)
                e.call("thread/queue/reorder",threadId=tid,queuedSubmissionIds=[],expected_error=-32600)

if __name__=="__main__":
    unittest.main(verbosity=2)
