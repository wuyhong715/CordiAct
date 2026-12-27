"""Public Responses summaries, including the editor event order and CLI view."""
import json
import threading
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, message, sse
from tui import Tty
from websocket import enable

PARTS = ["Inspecting files", "Reviewing changes"]
HIDDEN = "TEST-PRIVATE-CONTENT"
OPAQUE = "TEST-OPAQUE-DATA"


def stream(req, n, *, hold=None, drop=False, private=True):
    item = dict(type="reasoning", id="rs_one",
                summary=[dict(type="summary_text", text=part) for part in PARTS],
                encrypted_content=OPAQUE)
    for event in sse([item, message("done")], n):
        if event["type"] == "response.output_item.added" and event["item"]["id"]=="rs_one":
            yield {**event,"item":{**item,"summary":[]}}
            for i,text in enumerate(PARTS):
                meta=dict(item_id="rs_one",output_index=0,summary_index=i)
                yield dict(type="response.reasoning_summary_part.added",**meta,
                           part={"type":"summary_text","text":""})
                for chunk in (text[:5], text[5:]):
                    yield dict(type="response.reasoning_summary_text.delta",**meta,delta=chunk)
                if private:
                    yield dict(type="response.reasoning_text.delta",output_index=0,content_index=0,
                               item_id="rs_one",delta=HIDDEN)
                if hold is not None:
                    assert hold.wait(9)
                if drop:
                    return
                yield dict(type="response.reasoning_summary_text.done",**meta,text=text)
        else:
            yield event


def events(binary, ws=False):
    def fixture(req,n):
        return sse([],n) if req.get("generate") is False else stream(req,n,private=binary==BIN)
    with Api(fixture) as api:
        if ws:
            enable(api)
        with Editor(api,binary) as e:
            e.initialize()
            tid=e.start(model="gpt-5.4")
            turn=e.turn(tid,summary="concise")
            e.complete()
            result=[]
            for frame in e.frames:
                p=frame.get("params",{})
                method=frame.get("method","")
                item=p.get("item",{})
                if item.get("type")=="reasoning":
                    result.append((method,item["id"],item["summary"],item["content"]))
                elif method.startswith("item/reasoning/"):
                    assert (p["threadId"],p["turnId"])==(tid,turn)
                    result.append((method,p["itemId"],p["summaryIndex"],p.get("delta")))
                elif item.get("type")=="agentMessage":
                    result.append((method,item["id"]))
            assert all(marker not in json.dumps(e.frames) for marker in (HIDDEN,OPAQUE))
            return result


class Summaries(unittest.TestCase):
    def test_public_parts_and_item_completion_match_the_release(self):
        expected=events(REFERENCE)
        self.assertEqual([e[-1] for e in expected if e[0].endswith("TextDelta")],
                         ["Inspe","cting files","Revie","wing changes"])
        self.assertEqual(events(BIN),expected)
        self.assertEqual(events(BIN,True),expected)

    def test_exec_emits_one_completed_summary(self):
        for binary in [REFERENCE,BIN]:
            with Api(lambda r,n:stream(r,n,private=binary==BIN)) as api:
                res=api.run(binary,"exec","--json","-m","gpt-5.4","-c","model_reasoning_summary=concise","go")
                frames=[json.loads(s) for s in res.stdout.splitlines()]
                self.assertEqual([(f["type"],f["item"]["text"]) for f in frames
                                  if f.get("item",{}).get("type")=="reasoning"],
                                 [("item.completed","\n".join(PARTS))])
                for marker in (OPAQUE,HIDDEN):
                    self.assertNotIn(marker,res.stderr+res.stdout)

    def test_visible_partial_summary_is_not_retried(self):
        with Api(lambda r,n:stream(r,n,drop=True)) as api:
            cfg=api.codex/"config.toml"
            cfg.write_text(cfg.read_text().replace("stream_max_retries = 0","stream_max_retries = 2"))
            with Editor(api) as e:
                e.initialize()
                e.turn(e.start())
                e.wait("item/reasoning/summaryTextDelta")
                e.complete(expected="failed")
                self.assertEqual(len(api.requests),1)
                self.assertNotIn(HIDDEN,json.dumps(e.frames))

    def test_terminal_shows_progress_before_completion(self):
        hold=threading.Event()
        with Api(lambda r,n:stream(r,n,hold=hold)) as api,Tty(api) as ui:
            try:
                ui.expect("开始编程对话")
                ui.send("go\r")
                ui.expect(PARTS[0],6)
                self.assertNotIn(b"done",ui.raw)
            finally:
                hold.set()
            ui.expect("done")
            ui.expect("默认模式")
            ui.send("\x14")
            ui.expect(PARTS[1])
            ui.exit()
            self.assertNotIn(HIDDEN.encode(),ui.raw)
            self.assertNotIn(OPAQUE.encode(),ui.raw)


if __name__=="__main__":
    unittest.main(verbosity=2)
