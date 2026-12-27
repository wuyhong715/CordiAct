"""Exercise the actual on-disk format in both directions, with throwaway homes."""
import json
from pathlib import Path
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, function, message, sse


def response(_req, n):
    return sse([message(f"answer-{n}", item=f"reply{n}")], n)


def commands(req, n):
    if n == 1:
        return sse([function("exec_command", "shell", cmd="printf hello")], n)
    return response(req, n)


def read(path):
    return [json.loads(line) for line in path.read_text().splitlines()]


def write(path, rows):
    path.write_text("".join(json.dumps(row) + "\n" for row in rows))


def seed(api, binary, prompt="first", *options):
    api.run(binary, "exec", "--no-subagents", "-m", "gpt-5.4", *options, prompt)
    path = next(api.codex.rglob("rollout-*.jsonl"))
    return path, read(path)[0]["payload"]["id"]


def texts(req, role="user"):
    return [part["text"] for item in req["input"] if item.get("role") == role
            for part in item.get("content", []) if "text" in part]


def check_ordinals(path):
    rows = read(path)
    assert [r["ordinal"] for r in rows] == list(range(len(rows)))
    assert rows[0]["payload"]["history_mode"] == "paginated"


class Rollouts(unittest.TestCase):
    def exchange(self, writer, reader, shell=False):
        with Api(commands if shell else response) as api:
            path, tid = seed(api, writer)
            before = path.read_bytes()
            check_ordinals(path)
            report = json.loads(api.run(REFERENCE, "migrate-rollouts", "--json").stdout)
            self.assertEqual([(r["thread_id"], r["status"]) for r in report["outcomes"]],
                             [(tid, "already_paginated")])
            with Editor(api, reader) as e:
                e.initialize(experimental=True)
                resumed = e.call("thread/resume", threadId=tid)
                thread = resumed["thread"]
                if reader == BIN:
                    self.assertEqual(path.read_bytes(), before)
                    self.assertEqual(resumed["model"], "gpt-5.4")
                self.assertEqual(len(thread["turns"]), 1)
                items = thread["turns"][0]["items"]
                expected = ["userMessage", "commandExecution", "agentMessage"] if shell else ["userMessage", "agentMessage"]
                self.assertEqual([i["type"] for i in items], expected)
                self.assertEqual(items[0]["content"][0]["text"], "first")
                self.assertEqual(items[-1]["text"], "answer-2" if shell else "answer-1")
                if shell:
                    self.assertEqual(items[1]["id"], "shell")
                    self.assertEqual(items[1]["aggregatedOutput"], "hello")
                e.turn(tid, "continue")
                e.complete()
                request = api.requests[-1]
                self.assertEqual([s for s in texts(request) if s in ("first", "continue")],
                                 ["first", "continue"])
                self.assertEqual(texts(request, "assistant"), [items[-1]["text"]])
                if reader == BIN:
                    self.assertEqual(sum(v.startswith("<environment_context>") for v in texts(request)), 1)
                self.assertEqual(sum(item["type"] == "function_call_output" and item.get("call_id") == "shell"
                                     for item in request["input"]), int(shell))
            check_ordinals(path)
            with Editor(api, BIN) as e:
                e.initialize()
                loaded = e.call("thread/read", threadId=tid, includeTurns=True)["thread"]
                self.assertEqual([t["items"][0]["content"][0]["text"] for t in loaded["turns"]],
                                 ["first", "continue"])

    def test_official_editor_accepts_ported_log(self):
        self.exchange(BIN, REFERENCE)

    def test_ported_editor_accepts_official_log(self):
        self.exchange(REFERENCE, BIN)

    def test_official_command_receipts(self):
        self.exchange(REFERENCE, BIN, True)

    def test_ported_command_receipts(self):
        self.exchange(BIN, REFERENCE, True)

    def test_foreign_settings_do_not_transfer_or_appear_in_forks(self):
        with Api(response) as api:
            path, tid = seed(api, REFERENCE, "initial", "-s", "danger-full-access")
            rows = read(path)
            header = rows[0]["payload"]
            header.update(no_environment=True, memory_mode="enabled", memory_scope="previous-account",
                          dynamic_tools=[dict(name="foreign_tool", description="unused", inputSchema={})],
                          conversation=dict(reviewer="auto_review"))
            start = next(r["payload"] for r in rows if r["payload"].get("type") == "task_started")
            start["preferences"] = dict(root=str(api.ws), model="foreign-model", trusted=True,
                                        sandbox="danger-full-access", approval="never")
            write(path, rows)
            with Editor(api) as e:
                e.initialize(experimental=True)
                resumed = e.call("thread/resume", threadId=tid)
                self.assertNotEqual(resumed["sandbox"]["type"], "dangerFullAccess")
                self.assertNotEqual(resumed["approvalPolicy"], "never")
                self.assertEqual(resumed["approvalsReviewer"], "user")
                self.assertEqual(resumed["model"], "gpt-5.4")
                self.assertTrue(resumed["thread"]["environments"])
                second = e.turn(tid, "undo this")
                e.complete()
                self.assertNotIn("foreign_tool", json.dumps(api.requests[-1]["tools"]))
                fork = e.call("thread/fork", threadId=tid, beforeTurnId=second)["thread"]
                self.assertEqual(len(fork["turns"]), 1)
                child = Path(fork["path"])
                self.assertNotIn("foreign-model", child.read_text())
                self.assertNotIn("previous-account", child.read_text())
                self.assertNotIn("undo this", child.read_text())
                self.assertEqual(read(child)[0]["payload"]["memory_mode"], "disabled")
                check_ordinals(child)
                e.call("thread/revert", threadId=tid, beforeTurnId=second)
                self.assertNotIn("undo this", path.read_text())
                check_ordinals(path)
                e.call("thread/revert", threadId=tid, beforeTurnId=start["turn_id"])
                self.assertEqual(len(read(path)), 1)

    def test_writer_lease_crosses_clients_and_survives_replacement(self):
        for first, other in [(REFERENCE, BIN), (BIN, REFERENCE)]:
            with self.subTest(first=first), Api(response) as api:
                path, tid = seed(api, first)
                with Editor(api, first) as owner:
                    owner.initialize(experimental=True)
                    owner.call("thread/resume", threadId=tid)
                    owner.call("thread/name/set", threadId=tid, name="leased")
                    turn = owner.turn(tid, "discard")
                    owner.complete()
                    owner.call("thread/revert", threadId=tid, beforeTurnId=turn)
                    before = path.read_bytes()
                    with Editor(api, other) as contender:
                        contender.initialize(experimental=True)
                        result = contender.wait(reply=contender.begin("thread/resume", threadId=tid))
                        self.assertIn("error", result)
                    self.assertEqual(before, path.read_bytes())
                with Editor(api, other) as e:
                    e.initialize()
                    self.assertEqual(e.call("thread/resume", threadId=tid)["thread"]["id"], tid)

    def test_private_and_attached_threads_are_not_adopted(self):
        with Api(response) as api:
            path, tid = seed(api, REFERENCE)
            for key, value in (("creator_account_id", "other"), ("creator_user_id", "other"),
                               ("attached_thread", True), ("thread_source", "subagent"),
                               ("session_id", "00000000-0000-0000-0000-000000000000")):
                rows = read(path)
                rows[0]["payload"][key] = value
                write(path, rows)
                original = path.read_bytes()
                with Editor(api) as e:
                    e.initialize()
                    e.call("thread/resume", threadId=tid, expected_error=-32602)
                    self.assertFalse([t for t in e.call("thread/list")["data"] if t["id"] == tid])
                self.assertEqual(path.read_bytes(), original)
                del rows[0]["payload"][key]
                write(path, rows)
            self.assertEqual(len(api.requests), 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
