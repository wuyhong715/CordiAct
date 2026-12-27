"""Check durable attention markers and stale client writes against the pinned server."""
import unittest
from uuid import UUID

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, sse, message
from submissions import reply, saved

UPDATE="thread/readState/update"
CHANGED="thread/readState/changed"


def state(e,tid):
    return e.call("thread/read",threadId=tid,includeTurns=False)["readState"]


def mark(e,tid,op,rev):
    return e.call(UPDATE,threadId=tid,operation={"type":op},expectedRevision=rev)["readState"]


def conflict(e,tid,rev,expected):
    request=e.begin(UPDATE,threadId=tid,operation={"type":"read"},expectedRevision=rev)
    error=e.wait(reply=request)["error"]
    assert error["data"]=={"reason":"readStateConflict","readState":expected}
    return error["code"],error["message"]


def trace(binary):
    with Api(reply) as api:
        with Editor(api,binary) as e:
            e.initialize(experimental=True)
            tid=e.start()
            assert state(e,tid) is None
            e.call(UPDATE,threadId=tid,operation={"type":"read"},expectedRevision="initial:"+tid,expected_error=-32600)
            t=e.turn(tid,"one")
            e.complete()
            initial=state(e,tid)
            assert initial["firstUnread"]=={"type":"turn","turnId":t}
            assert e.call("thread/list")["readStates"][tid]==initial
            marked=mark(e,tid,"read",initial["revision"])
            assert marked["firstUnread"] is None
            err=conflict(e,tid,initial["revision"],marked)
            explicit=mark(e,tid,"unread",marked["revision"])
            again=mark(e,tid,"unread",explicit["revision"])
            assert again["firstUnread"]==explicit["firstUnread"]=={"type":"threadStart"}
            e.turn(tid,"two")
            e.complete()
            current=state(e,tid)
            assert current["firstUnread"]==explicit["firstUnread"]
            assert len({UUID(x["revision"]) for x in [initial,marked,explicit,again,current]})==5
            changes=[f["params"]["readState"] for f in e.frames if f.get("method")==CHANGED]
            assert changes==[initial,marked,explicit,again,current],changes
        with Editor(api,binary) as e:
            e.initialize()
            assert state(e,tid)==current
            e.call(UPDATE,threadId=tid,operation={"type":"read"},expectedRevision=current["revision"],expected_error=-32600)
            assert not any(f.get("method")==CHANGED for f in e.frames)
        return err,len(changes)


class ReadState(unittest.TestCase):
    def test_release_read_state_and_conflict(self):
        self.assertEqual(trace(REFERENCE),trace(BIN))

    def test_exec_and_two_editors(self):
        with Api(reply) as api:
            tid=saved(api)
            with Editor(api) as a,Editor(api) as b:
                a.initialize(experimental=True)
                b.initialize(experimental=True)
                x=state(a,tid)
                self.assertEqual(x,state(b,tid))
                self.assertEqual(x["firstUnread"]["type"],"turn")
                changed=mark(b,tid,"read",x["revision"])
                self.assertEqual(conflict(a,tid,x["revision"],changed)[0],-32600)
                self.assertEqual(state(a,tid),changed)
                a.call("thread/resume",threadId=tid)
                self.assertEqual(state(a,tid),changed)
                t=a.turn(tid,"new")
                a.complete()
                self.assertEqual(state(b,tid)["firstUnread"]["turnId"],t)
                a.call("thread/revert",threadId=tid,beforeTurnId=t)
                self.assertIsNone(state(b,tid)["firstUnread"])

    def test_muted_and_ephemeral(self):
        with Api(lambda _,n:sse([message("<decision>DONT_NOTIFY</decision>")],n)) as api, Editor(api) as e:
            e.initialize(experimental=True)
            for ephemeral in (False,True):
                tid=e.start(ephemeral=ephemeral)
                e.turn(tid)
                e.complete()
                self.assertEqual(state(e,tid),None if ephemeral else {"firstUnread":None,"revision":"initial:"+tid})
            self.assertFalse(any(f.get("method")==CHANGED for f in e.frames))


if __name__=="__main__":
    unittest.main(verbosity=2)
