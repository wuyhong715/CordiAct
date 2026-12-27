"""Two app-server clients connected to one listener, including interrupted links."""
import json
import threading
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from remote import listener
from responses import Api, function, message, sse
from tui import reply


def lifecycle(binary):
    with Api(reply) as api:
        path=api.tmp/"control.sock"
        with listener(api,binary,"unix://"+str(path)):
            with Editor(api,binary,socket=path) as a, Editor(api,binary,socket=path) as b:
                a.initialize(experimental=True)
                b.initialize(experimental=True,opt_out=["item/agentMessage/delta"])
                tid=a.start()
                assert b.call("thread/loaded/list")["data"]==[tid]
                assert any(f.get("method")=="thread/started" for f in b.frames)
                a.turn(tid,"first")
                a.complete()
                replay=b.call("thread/resume",threadId=tid)["thread"]
                assert len(replay["turns"])==1
                assert not any(f.get("method")=="turn/started" for f in b.frames)
                turn=a.turn(tid,"hello")
                assert a.complete()["id"]==b.complete()["id"]==turn
                assert not any(f.get("method")=="item/agentMessage/delta" for f in b.frames)
                assert any(f.get("method")=="item/agentMessage/delta" for f in a.frames)
                state=[a.call("thread/unsubscribe",threadId=tid)["status"] for _ in range(2)]
                b.turn(tid,"continue")
                b.complete()
            with Editor(api,binary,socket=path) as c:
                c.initialize(experimental=True)
                assert c.call("thread/loaded/list")["data"]==[tid]
                state.append(c.call("thread/unsubscribe",threadId=tid)["status"])
                replay=c.call("thread/resume",threadId=tid)["thread"]
                state.append(c.call("thread/unsubscribe",threadId=tid)["status"])
                assert c.call("thread/loaded/list")["data"]==[tid]
                return state,len(replay["turns"]),len(api.requests)


class Subscriptions(unittest.TestCase):
    def test_unsubscribe_only_detaches_one_client(self):
        result=lifecycle(REFERENCE)
        self.assertEqual(result, (["unsubscribed","notSubscribed","notSubscribed","unsubscribed"],3,3))
        self.assertEqual(lifecycle(BIN),result)

    def test_active_turn_is_not_cancelled_by_disconnect(self):
        began,finish=threading.Event(),threading.Event()
        def response(_,n):
            began.set()
            if not finish.wait(15):
                raise AssertionError("a disconnected client held the turn open")
            return sse([message("done")],n)
        with Api(response) as api:
            path=api.tmp/"control.sock"
            with listener(api,BIN,"unix://"+str(path)):
                try:
                    with Editor(api,socket=path) as a:
                        a.initialize(experimental=True)
                        tid=a.start()
                        turn=a.turn(tid)
                        self.assertTrue(began.wait(5))
                    with Editor(api,socket=path) as b:
                        b.initialize(experimental=True)
                        self.assertEqual(b.call("thread/resume",threadId=tid)["thread"]["status"]["type"],"active")
                        finish.set()
                        self.assertEqual(b.complete()["id"],turn)
                        self.assertEqual(len(api.requests),1)
                finally:
                    finish.set()

    def test_pending_approval_survives_reconnect(self):
        def response(_,n):
            item=(function("exec_command","call",cmd="printf once",sandbox_permissions="require_escalated",
                           justification="local approval fixture") if n==1 else message("ok"))
            return sse([item],n)
        with Api(response) as api:
            path=api.tmp/"control.sock"
            with listener(api,BIN,"unix://"+str(path)):
                method="item/commandExecution/requestApproval"
                with Editor(api,socket=path) as a:
                    a.initialize(experimental=True)
                    tid=a.start(approvalPolicy="on-request")
                    turn=a.turn(tid)
                    initial=a.wait(method)
                with Editor(api,socket=path) as b:
                    b.initialize(experimental=True)
                    b.call("thread/resume",threadId=tid)
                    prompt=b.wait(method)
                    self.assertEqual(initial["params"],prompt["params"])
                    self.assertEqual(len(api.requests),1)
                    b.send({"id":prompt["id"],"result":{"decision":"accept"}})
                    self.assertEqual(turn,b.complete()["id"])
                    self.assertEqual(len(api.requests),2)
                    outputs=[i for i in api.requests[-1]["input"] if i["type"]=="function_call_output"]
                    self.assertEqual(len(outputs),1)
                    self.assertIn("once",json.dumps(outputs[0]["output"]))


if __name__=="__main__":
    unittest.main(verbosity=2)
