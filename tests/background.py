"""Compare unified-exec ownership, process IDs and pagination to 0.180.0."""
import re
import time
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from permissions import cmd, reply, sequence
from responses import Api, function, message, sse

PREFIX = "thread/backgroundTerminals/"


def alive(e, tid):
    return e.call(PREFIX + "list", threadId=tid)["data"]


def eventually(test, seconds=5):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        if test():
            return
        time.sleep(.05)
    raise AssertionError("background terminal did not change state")


def exercise(binary):
    commands = {"left": "echo first; sleep 45", "right": "echo second; sleep 45"}
    tasks = [cmd(k, c, yield_time_ms=100, workdir="nested") for k, c in commands.items()]
    with Api(sequence(*tasks, message("ready"))) as api, Editor(api, binary) as e:
        sub = api.ws / "nested"
        sub.mkdir()
        e.initialize(experimental=True)
        tid, other = e.start(), e.start()
        e.turn(tid)
        e.complete()
        starts = {f["params"]["item"]["id"]: f["params"]["item"] for f in e.frames
                  if f.get("method") == "item/started" and f["params"]["item"]["type"] == "commandExecution"}
        rows = alive(e, tid)
        assert len(rows) == 2 and not alive(e, other)
        for row in rows:
            key = row["itemId"]
            assert starts[key]["cwd"] == row["cwd"] == str(sub)
            assert row["command"] == commands[key]
            assert starts[key]["processId"] == row["processId"]
            assert "session ID " + row["processId"] in reply(api, key)["output"]
        first, last = [r["processId"] for r in rows]
        assert int(first) < int(last)
        for limit in (0, 1):
            assert e.call(PREFIX+"list", threadId=tid, limit=limit) == {
                "data": rows[:1], "nextCursor": first}
        assert e.call(PREFIX+"list", threadId=tid, cursor=first) == {
            "data": rows[1:], "nextCursor": None}
        assert e.call(PREFIX+"list", threadId=tid, cursor=last) == {"data": [], "nextCursor": None}
        for bad in ("7.5", "", "1 ", "0x44", "2147483648", "-2147483649"):
            e.call(PREFIX+"list", threadId=tid, cursor=bad, expected_error=-32600)
            e.call(PREFIX+"terminate", threadId=tid, processId=bad, expected_error=-32600)
        assert e.call(PREFIX+"terminate", threadId=other, processId=first) == {"terminated": False}
        assert e.call(PREFIX+"clean", threadId=other) == {}
        assert alive(e, tid) == rows
        assert e.call(PREFIX+"terminate", threadId=tid, processId=first) == {"terminated": True}
        assert e.call(PREFIX+"terminate", threadId=tid, processId=first) == {"terminated": False}
        assert alive(e, tid) == rows[1:]
        assert e.call(PREFIX+"clean", threadId=tid) == {}
        eventually(lambda: not alive(e, tid))
        assert len(api.requests) == 3


class Background(unittest.TestCase):
    def test_official(self):
        for binary in (REFERENCE, BIN):
            with self.subTest(binary=binary):
                exercise(binary)

    def test_capability(self):
        for binary in (REFERENCE, BIN):
            with Api(sequence()) as api, Editor(api, binary) as e:
                e.initialize()
                tid = e.start()
                for method in ("list", "clean", "terminate"):
                    args = {"processId":"1"} if method == "terminate" else {}
                    e.call(PREFIX+method, threadId=tid, expected_error=-32600, **args)

    def test_exit_is_hidden_without_consuming_final_bytes(self):
        def response(req, n):
            if n == 1:
                tool = cmd("begin", "while [ ! -e ready ]; do sleep .05; done; echo retained", yield_time_ms=100)
            elif n == 3:
                out = reply(api, "begin")["output"]
                pid = int(re.search(r"session ID (\d+)", out)[1])
                tool = function("write_stdin", "read", session_id=pid, chars="", yield_time_ms=2000)
            else:
                tool = message("ok", item="text_"+str(n))
            return sse([tool], n)

        with Api(response) as api, Editor(api) as e:
            e.initialize(experimental=True)
            tid = e.start()
            e.turn(tid)
            e.complete()
            assert len(alive(e, tid)) == 1
            (api.ws/"ready").touch()
            eventually(lambda: not alive(e, tid))
            e.turn(tid, "read the remaining output")
            e.complete()
            out = reply(api, "read")["output"]
            assert "retained" in out and "exited with code 0" in out, out

    def test_stop_during_initial_poll(self):
        tasks = [cmd("running", "sleep 45", yield_time_ms=40000), message("stopped")]
        with Api(sequence(*tasks)) as api, Editor(api) as e:
            e.initialize(experimental=True)
            tid = e.start()
            e.turn(tid)
            eventually(lambda: alive(e, tid))
            pid = alive(e, tid)[0]["processId"]
            assert e.call(PREFIX+"terminate", threadId=tid, processId=pid)["terminated"]
            e.complete()
            assert not alive(e, tid)
            assert "exited with code" in reply(api,"running")["output"]


if __name__ == "__main__":
    unittest.main(verbosity=2)
