"""0.180.0 thread-store fork boundaries, including the active parent case."""
import json
from pathlib import Path
import threading
import unittest

from app_server import Editor
from history import model
from injections import INJECT, note
from parity import BIN, REFERENCE
from responses import Api


def snapshot(editor, parent, ids, **args):
    fork = editor.call("thread/fork", threadId=parent, **args)["thread"]
    return (fork["preview"], fork["forkedFromId"] == parent, fork["ephemeral"],
            [(ids.index(t["id"]), t["status"]) for t in fork["turns"]])


def trace(binary):
    results = []
    with Api(model) as api, Editor(api, binary) as e:
        e.initialize(experimental=True)
        tid = e.start()
        ids = []
        for text in ["one", "two", "three"]:
            ids.append(e.turn(tid, text))
            e.complete()
        for p in [
            dict(lastTurnId=ids[1]), dict(beforeTurnId=ids[0]),
            dict(beforeTurnId=ids[2]), dict(lastTurnId=ids[0], excludeTurns=True),
            dict(ephemeral=True, excludeTurns=True, lastTurnId=ids[1]),
        ]:
            results.append(snapshot(e, tid, ids, **p))
        for p in [
            dict(beforeTurnId=ids[0], lastTurnId=ids[0]),
            dict(lastTurnId="absent"), dict(beforeTurnId="missing"),
            dict(ephemeral=True, lastTurnId=ids[1]),
        ]:
            results.append(e.call("thread/fork", threadId=tid, expected_error=-32600, **p)["message"])
    with Api(model) as api, Editor(api, binary) as e:
        e.initialize()
        tid = e.start()
        first = e.turn(tid)
        e.complete()
        results.append(e.call("thread/fork", threadId=tid, beforeTurnId=first,
                              expected_error=-32600)["message"])
        results.append(snapshot(e, tid, [first], lastTurnId=first))
    return results


def active_trace(binary):
    gate, reached = threading.Event(), threading.Event()
    def blocking(req, n):
        if n == 2:
            reached.set()
            gate.wait(15)
        return model(req, n)
    with Api(blocking) as api, Editor(api, binary) as e:
        e.initialize(experimental=True)
        tid = e.start()
        first = e.turn(tid, "first")
        e.complete()
        pending = e.turn(tid, "running")
        try:
            assert reached.wait(10)
            error = e.call("thread/fork", threadId=tid, lastTurnId=pending, expected_error=-32600)
            ids = [first, pending]
            results = [error["message"].replace(pending, "<id>"),
                       snapshot(e, tid, ids, beforeTurnId=pending),
                       snapshot(e, tid, ids, lastTurnId=first),
                       snapshot(e, tid, ids)]
        finally:
            gate.set()
        e.complete()
        return results


class Forks(unittest.TestCase):
    def test_release_boundaries_and_capabilities(self):
        self.assertEqual(trace(BIN), trace(REFERENCE))

    def test_in_progress_turn_does_not_consume_the_parent(self):
        self.assertEqual(active_trace(BIN), active_trace(REFERENCE))

    def test_explicit_cwd_changes_only_the_destination(self):
        with Api(model) as api, Editor(api) as e:
            e.initialize()
            tid = e.start()
            first = e.turn(tid, "shared input")
            e.complete()
            other = api.tmp / "other"
            other.mkdir()
            fork = e.call("thread/fork", threadId=tid, lastTurnId=first, cwd=str(other))["thread"]
            self.assertEqual(fork["cwd"], str(other))
            self.assertEqual([t["id"] for t in fork["turns"]], [first])
            self.assertEqual(e.call("thread/read", threadId=tid)["thread"]["cwd"], str(api.ws))

    def test_cut_model_history_on_disk_and_after_restart(self):
        with Api(model) as api:
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid = e.start()
                first = e.turn(tid, "stable prefix")
                e.complete()
                e.call(INJECT, threadId=tid, items=[note("between turns")])
                second = e.turn(tid, "excluded suffix")
                e.complete()
                e.call("thread/compact/start", threadId=tid)
                e.complete()
                e.turn(tid, "after compaction")
                e.complete()
            with Editor(api) as e:
                e.initialize(experimental=True)
                through, before, blank = [
                    e.call("thread/fork", threadId=tid, **p)["thread"]
                    for p in (dict(lastTurnId=first), dict(beforeTurnId=second),
                              dict(beforeTurnId=first))
                ]
                self.assertNotIn("between turns", Path(through["path"]).read_text())
                self.assertIn("between turns", Path(before["path"]).read_text())
                self.assertNotIn("stable prefix", Path(blank["path"]).read_text())
                for fork in [through, before, blank]:
                    raw = Path(fork["path"]).read_text()
                    self.assertNotIn("excluded suffix", raw)
                    self.assertNotIn("after compaction", raw)
                    self.assertNotIn("reply 3", raw)
            with Editor(api) as e:
                e.initialize()
                for fork in [through, before, blank]:
                    loaded = e.call("thread/resume", threadId=fork["id"])["thread"]
                    self.assertEqual([t["id"] for t in loaded["turns"]],
                                     [] if fork is blank else [first])
                    e.turn(fork["id"], "next")
                    e.complete()
                    request = json.dumps(api.requests[-1]["input"])
                    self.assertEqual("stable prefix" in request, fork is not blank)
                    self.assertEqual("between turns" in request, fork is before)
                    self.assertNotIn("excluded suffix", request)
                    self.assertNotIn("after compaction", request)
                nested = e.call("thread/fork", threadId=through["id"], lastTurnId=first)["thread"]
                self.assertEqual([t["id"] for t in nested["turns"]], [first])
                self.assertNotIn("next", Path(nested["path"]).read_text())
                original = e.call("thread/read", threadId=tid, includeTurns=True)["thread"]
                self.assertIn(second, [t["id"] for t in original["turns"]])


if __name__ == "__main__":
    unittest.main(verbosity=2)
