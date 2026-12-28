"""Verify the stdio editor path with the official rust-v0.180.0 protocol.

The released app-server runs solely as an independent test oracle. Its model
and the port's model use the same local, deterministic Responses endpoint.
"""
from pathlib import Path
import functools
import json
import queue
import subprocess
import threading
import time
import unittest

from jsonschema import Draft7Validator

from parity import BIN, PATCH, REFERENCE, ROOT
from responses import Api, function, message, patch, sse


SCHEMAS = ROOT / ".upstream/codex-rs/app-server-protocol/schema/json"
SPECIAL = {
    "initialize": "v1/InitializeResponse",
    "config/value/write": "v2/ConfigWriteResponse",
    "config/batchWrite": "v2/ConfigWriteResponse",
    "fuzzyFileSearch": "FuzzyFileSearchResponse",
    "fuzzyFileSearch/sessionUpdated": "FuzzyFileSearchSessionUpdatedNotification",
    "fuzzyFileSearch/sessionCompleted": "FuzzyFileSearchSessionCompletedNotification",
    "thread/name/set":"v2/ThreadSetNameResponse",
    "thread/inject_items":"v2/ThreadInjectItemsResponse",
    "item/autoApprovalReview/started": "v2/ItemGuardianApprovalReviewStartedNotification",
    "item/autoApprovalReview/completed": "v2/ItemGuardianApprovalReviewCompletedNotification",
    "account/read": "v2/GetAccountResponse",
    "account/rateLimits/read": "v2/GetAccountRateLimitsResponse",
    "account/login/start": "v2/LoginAccountResponse",
    "account/login/cancel": "v2/CancelLoginAccountResponse",
    "account/logout": "v2/LogoutAccountResponse",
    "item/commandExecution/outputDelta":"v2/CommandExecutionOutputDeltaNotification",
    "item/plan/delta": "v2/PlanDeltaNotification",
    "item/agentMessage/delta": "v2/AgentMessageDeltaNotification",
    "item/reasoning/summaryPartAdded":"v2/ReasoningSummaryPartAddedNotification",
    "item/reasoning/summaryTextDelta":"v2/ReasoningSummaryTextDeltaNotification",
    "thread/compacted": "v2/ContextCompactedNotification",
    "item/commandExecution/requestApproval": "CommandExecutionRequestApprovalParams",
    "item/fileChange/requestApproval": "FileChangeRequestApprovalParams",
    "item/permissions/requestApproval": "PermissionsRequestApprovalParams",
    "item/tool/requestUserInput": "ToolRequestUserInputParams",
    "item/tool/call":"DynamicToolCallParams",
    "mcpServerStatus/list": "v2/ListMcpServerStatusResponse",
    "mcpServer/resource/read": "v2/McpResourceReadResponse",
    "mcpServer/startupStatus/updated": "v2/McpServerStatusUpdatedNotification",
    "mcpServer/elicitation/request": "McpServerElicitationRequestParams",
}


@functools.lru_cache(maxsize=1)
def experimental_schemas():
    # Use the release archive independently of the product's exporter.
    import os
    source = SCHEMAS.parent / "precomputed/app-server-exports-experimental.json.zst"
    decode = "const doc=JSON.parse(require('node:zlib').zstdDecompressSync(require('fs').readFileSync(0)));process.stdout.write(JSON.stringify(doc.json_schema))"
    return json.loads(subprocess.check_output([os.environ.get("CORDIACT_NODE","node"),"-e",decode],input=source.read_bytes()))

@functools.lru_cache(maxsize=None)
def validator(method, is_response):
    name = "".join(s[:1].upper() + s[1:] for s in method.split("/"))
    schema = SPECIAL.get(method, "v2/" + name + ("Response" if is_response else "Notification"))
    filename=schema+".json"
    file=SCHEMAS/filename
    return Draft7Validator(json.loads(file.read_text() if file.exists() else experimental_schemas()[filename]))


def check_schema(method, payload, response=False):
    if method in ("plugin/transaction/completed", "plugin/transaction/failed"):
        return
    if response and method=="thread/readState/update":
        # This experimental response has no standalone generated schema.
        # The published notification references exactly the same ReadState.
        if set(payload)!={"readState"}: raise AssertionError((method,payload))
        return check_schema("thread/readState/changed",{"threadId":"00000000-0000-0000-0000-000000000000",**payload})
    if response and method=="thread/backgroundTerminals/list":
        fields={"itemId","processId","command","cwd","osPid","cpuPercent","rssKb"}
        if (set(payload)!={"data","nextCursor"} or not isinstance(payload["data"],list)
            or not (payload["nextCursor"] is None or isinstance(payload["nextCursor"],str))
            or any(set(t)!=fields or not all(isinstance(t[k],str) for k in
                ("itemId","processId","command","cwd")) or
                any(t[k] is not None for k in ("osPid","cpuPercent","rssKb"))
                for t in payload["data"])):
            raise AssertionError((method,payload))
        return
    if response and method=="thread/backgroundTerminals/terminate":
        if set(payload)!={"terminated"} or not isinstance(payload["terminated"],bool):
            raise AssertionError((method,payload))
        return
    if response and method=="thread/guardianReview":
        a=payload.get("assessment",{})
        if (not isinstance(payload.get("callId"),str)
            or set(payload)-{"callId","assessment","usedRootEvidence"}
            or ("usedRootEvidence" in payload and payload["usedRootEvidence"] is not True)
            or set(a)!={"outcome","riskLevel","userAuthorization","rationale"}
            or a["outcome"] not in ("allow","deny")
            or a["riskLevel"] not in ("low","medium","high","critical")
            or a["userAuthorization"] not in ("unknown","low","medium","high")
            or not isinstance(a["rationale"],str)):
            raise AssertionError((method,payload))
        return
    if response and method=="thread/prepareApprovedPlan":
        if set(payload)!={"prompt"} or not isinstance(payload["prompt"],str):
            raise AssertionError((method,payload))
        return
    if response and method=="collaborationMode/list":
        if set(payload)!={"data"} or any(set(row)!={"name","mode","model","reasoning_effort"}
                                         for row in payload["data"]):
            raise AssertionError((method,payload))
        return
    if response and method in ("thread/backgroundTerminals/clean","thread/settings/update","fuzzyFileSearch/sessionStart", "fuzzyFileSearch/sessionUpdate",
                                "fuzzyFileSearch/sessionStop"):
        # Experimental response structs in protocol/common.rs have no schema export.
        if payload != {}: raise AssertionError((method,payload))
        return
    for error in validator(method, response).iter_errors(payload):
        raise AssertionError(f"{method} {list(error.path)} {error.message[:360]}")


def content(text):
    return [{"type": "text", "text": text, "text_elements": []}]


class Editor:
    def __init__(self, api, binary=BIN, cwd=None, opts=(), socket=None):
        self.api = api
        self.verify = binary == BIN
        # The reference can spawn a background marketplace Git fetch that
        # outlives the server and races cleanup of its throwaway CODEX_HOME.
        # Pass the same override to both clients so the sessionFlags layer
        # has the same input and fingerprint in configuration comparisons.
        flags = ["-c", "features.plugins=false"]
        args = (["node", str(Path(__file__).resolve().with_name("socket-editor.mjs")), str(socket)]
                if socket else [binary,"app-server", "--listen", "stdio://", *flags, *opts])
        self.proc = subprocess.Popen(
            args, env=api.env, cwd=cwd or api.ws,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
        )
        self.frames = []
        self.buffer = queue.Queue()
        self.methods = {}
        self.responses = {}
        self.reader = threading.Thread(target=self.read_stdout, daemon=True)
        self.reader.start()

    def read_stdout(self):
        try:
            for line in self.proc.stdout:
                self.buffer.put(line)
        finally:
            self.buffer.put(None)

    def send(self, obj):
        self.proc.stdin.write(json.dumps(obj, ensure_ascii=False) + "\n")
        self.proc.stdin.flush()

    def wait(self, method=None, reply=None):
        if reply is not None and reply in self.responses:
            return self.responses.pop(reply)
        deadline = time.monotonic() + 20
        while True:
            try:
                line = self.buffer.get(timeout=max(0, deadline - time.monotonic()))
            except queue.Empty as err:
                raise AssertionError(("timeout", method, reply, [
                    f.get("method", f.get("id")) for f in self.frames[-12:]])) from err
            if not line:
                raise AssertionError(("EOF", self.proc.poll(), self.proc.stderr.read()[-512:]))
            obj = json.loads(line)
            self.frames.append(obj)
            if "method" in obj:
                if self.verify:
                    check_schema(obj["method"], obj["params"])
                if obj["method"] == method:
                    return obj
                if "id" in obj:
                    raise AssertionError(f"unexpected server request {obj['method']}")
            elif obj.get("id") in self.methods:
                rid = obj["id"]
                if self.verify and "result" in obj:
                    check_schema(self.methods[rid], obj["result"], True)
                if reply == rid:
                    return obj
                self.responses[rid] = obj
            else:
                raise AssertionError(("unexpected response", str(obj)[:300]))

    def begin(self, method, **params):
        rid = len(self.methods) + 1
        self.methods[rid] = method
        self.send({"id": rid, "method": method, "params": params})
        return rid

    def call(self, method, *, expected_error=None, **params):
        rid = self.begin(method, **params)
        reply = self.wait(reply=rid)
        if expected_error is not None:
            assert reply["error"]["code"] == expected_error, (method, reply)
            return reply["error"]
        if "error" in reply:
            raise AssertionError((method, reply["error"]))
        return reply["result"]

    def initialize(self, opt_out=(), experimental=False):
        result = self.call("initialize", clientInfo=dict(name="fixture", title="Editor", version="1.0"),
                           capabilities=dict(experimentalApi=experimental, optOutNotificationMethods=list(opt_out)))
        assert result["platformFamily"] == "unix"
        self.send(dict(method="initialized", params={}))

    def start(self, **kw):
        p = dict(model="gpt-5.5", cwd=str(self.api.ws), sandbox="read-only", approvalPolicy="never")
        return self.call("thread/start", **{**p, **kw})["thread"]["id"]

    def turn(self, tid, value="say hello", **kw):
        return self.call("turn/start", threadId=tid, input=content(value), **kw)["turn"]["id"]

    def complete(self, expected="completed"):
        turn = self.wait("turn/completed")["params"]["turn"]
        assert turn["status"] == expected, str(turn)[:550]
        return turn

    def __enter__(self):
        return self

    def __exit__(self, exc, *_):
        try:
            self.proc.stdin.close()
            try:
                self.proc.wait(timeout=8)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait()
                if exc is None:
                    raise
            self.reader.join(timeout=2)
            if exc is None:
                assert not self.proc.returncode, self.proc.stderr.read()[-512:]
                if self.api.server.exceptions:
                    raise self.api.server.exceptions[0]
        finally:
            self.proc.stdout.close()
            self.proc.stderr.close()


def trace(binary):
    def respond(_, n):
        return sse([function("exec_command", "run", cmd="printf appserver") if n == 1
                    else message("reply")], n)

    with Api(respond) as api, Editor(api, binary) as editor:
        editor.initialize()
        first = editor.call("model/list", limit=2)
        assert len(first["data"]) == 2 and first["nextCursor"]
        assert editor.call("account/read")["account"] is None
        editor.call("skills/list", cwds=[str(api.ws)])
        tid = editor.start()
        turn = editor.turn(tid)
        assert editor.complete()["id"] == turn
        snapshot = editor.call("thread/read", threadId=tid, includeTurns=True)["thread"]
        events = [f["params"] for f in editor.frames if f.get("method") == "item/completed"]
        items = [p["item"] for p in events if p["turnId"] == turn]
        assert [i["type"] for i in items] == ["userMessage", "commandExecution", "agentMessage"]
        assert [i["id"] for i in items] == [i["id"] for i in snapshot["turns"][0]["items"]]
        assert items[1]["aggregatedOutput"].strip() == "appserver"
        assert any(t["id"] == tid for t in editor.call("thread/list", cwd=str(api.ws))["data"])
        assert tid in editor.call("thread/loaded/list")["data"]
        fork = editor.call("thread/fork", threadId=tid)["thread"]
        assert fork["id"] != tid and fork["forkedFromId"] == tid
        assert editor.call("thread/resume", threadId=tid)["thread"]["id"] == tid
        assert editor.call("thread/unsubscribe", threadId=tid)["status"] == "unsubscribed"
        final = "".join(f["params"]["delta"] for f in editor.frames
                        if f.get("method") == "item/agentMessage/delta")
        tokens = [f["params"]["tokenUsage"]["total"]["totalTokens"] for f in editor.frames
                  if f.get("method") == "thread/tokenUsage/updated"][-1]
        assert len(api.requests) == 2
        return (snapshot["preview"], items[1]["id"], items[1]["exitCode"], items[2]["id"],
                items[2]["text"], final, tokens)


class Protocol(unittest.TestCase):
    def test_compare_release(self):
        result = trace(BIN)
        self.assertEqual(result, ("say hello", "run", 0, "reply", "reply", "reply", 42))
        self.assertEqual(result, trace(REFERENCE))

    def test_errors_and_opt_out(self):
        with Api(lambda _, n: sse([message("done")], n)) as api, Editor(api) as editor:
            editor.call("thread/list", expected_error=-32002)
            editor.initialize(["item/agentMessage/delta"])
            editor.call("initialize", expected_error=-32600)
            editor.call("unknown/method", expected_error=-32601)
            editor.call("thread/start", sandbox="bad", expected_error=-32602)
            editor.call("thread/resume", threadId="../bad", expected_error=-32602)
            tid = editor.start(ephemeral=True)
            editor.call("turn/start", threadId=tid, input=[], expected_error=-32602)
            editor.turn(tid)
            editor.complete()
            self.assertFalse(any(f.get("method") == "item/agentMessage/delta" for f in editor.frames))
            self.assertEqual(editor.call("thread/list")["data"], [])
            self.assertFalse((api.codex / "sessions").exists())

    def test_approve_command_and_decline_patch(self):
        tasks = [function("exec_command", "exec", cmd="printf approved", justification="check",
                          sandbox_permissions="require_escalated"),
                 patch(PATCH), message("done")]
        with Api(lambda _, n: sse([tasks[n-1]], n)) as api, Editor(api) as editor:
            editor.initialize()
            tid = editor.start(approvalPolicy="on-request")
            turn = editor.turn(tid)
            cmd = editor.wait("item/commandExecution/requestApproval")
            self.assertEqual(cmd["params"]["turnId"], turn)
            self.assertEqual(cmd["params"]["itemId"], "exec")
            self.assertIn("printf approved", cmd["params"]["command"])
            self.assertEqual(cmd["params"]["cwd"], str(api.ws))
            editor.send({"id": cmd["id"], "result": {"decision": "accept"}})
            file = editor.wait("item/fileChange/requestApproval")
            self.assertEqual(file["params"]["itemId"], "patch_1")
            proposed = next(f["params"]["item"] for f in editor.frames
                            if f.get("method") == "item/started" and f["params"]["item"]["id"] == "patch_1")
            self.assertIn("+Hello", proposed["changes"][0]["diff"])
            editor.send({"id": file["id"], "result": {"decision": "decline"}})
            editor.complete()
            self.assertFalse((api.ws / "note.txt").exists())
            self.assertIn("approved", next(it["output"] for it in api.requests[1]["input"]
                                           if it.get("type") == "function_call_output"))
            statuses = [f["params"]["status"].get("activeFlags") for f in editor.frames
                        if f.get("method") == "thread/status/changed"]
            self.assertEqual(statuses.count(["waitingOnApproval"]), 2)

    def test_cli_editor_cli_and_another_root(self):
        with Api(lambda _, n: sse([message(f"reply{n}", item=f"msg{n}")], n)) as api:
            output = api.run(BIN, "exec", "--json", "terminal question").stdout
            tid = json.loads(output.splitlines()[0])["thread_id"]
            elsewhere = api.tmp / "other"
            elsewhere.mkdir()
            with Editor(api, cwd=elsewhere) as e:
                e.initialize()
                # The release excludes non-interactive exec threads from the default picker.
                for filters in ({},{"sourceKinds":[]},{"sourceKinds":["cli"]}):
                    self.assertEqual(e.call("thread/list", cwd=str(api.ws), **filters)["data"], [])
                listed = e.call("thread/list", cwd=str(api.ws), sourceKinds=["exec"])
                self.assertEqual([s["id"] for s in listed["data"]], [tid])
                self.assertEqual(e.call("thread/list", cwd=str(elsewhere))["data"], [])
                loaded = e.call("thread/read", threadId=tid, includeTurns=True)["thread"]
                self.assertEqual(loaded["cwd"], str(api.ws))
                self.assertEqual(loaded["turns"][0]["items"][0]["content"], content("terminal question"))
                self.assertEqual(loaded["turns"][0]["items"][1]["text"], "reply1")
                resumed = e.call("thread/resume", threadId=tid)["thread"]
                self.assertEqual(resumed["turns"], loaded["turns"])
                e.turn(tid, "from editor")
                e.complete()
            api.run(BIN, "exec", "resume", tid, "terminal again")
            with Editor(api) as e:
                e.initialize()
                turns = e.call("thread/read", threadId=tid, includeTurns=True)["thread"]["turns"]
                self.assertEqual([t["items"][-1]["text"] for t in turns], ["reply1","reply2","reply3"])
                self.assertIn("from editor", json.dumps(api.requests[-1]["input"]))

    def test_concurrent_threads_and_multiple_message_items(self):
        started, release = threading.Event(), threading.Event()

        def model(_, n):
            if n == 1:
                started.set()
                release.wait(10)
            return sse([message("comment", "commentary", f"info{n}"), message("end", item=f"last{n}")], n)

        with Api(model) as api, Editor(api) as editor:
            editor.initialize()
            slow, fast = editor.start(), editor.start()
            slow_id = editor.turn(slow)
            try:
                self.assertTrue(started.wait(8))
                fast_id = editor.turn(fast)
                self.assertEqual(editor.complete()["id"], fast_id)
                active = editor.call("thread/read", threadId=slow, includeTurns=True)["thread"]
                self.assertEqual(active["turns"][0]["status"], "inProgress")
            finally:
                release.set()
            self.assertEqual(editor.complete()["id"], slow_id)
            for t, n in [(slow, 1), (fast, 2)]:
                messages = [p["params"]["item"]["id"] for p in editor.frames
                            if p.get("method") == "item/completed" and p["params"]["threadId"] == t
                            and p["params"]["item"]["type"] == "agentMessage"]
                self.assertEqual(messages, [f"info{n}", f"last{n}"])

    def test_plan_update(self):
        update = function("update_plan", "plan", explanation="Next", plan=[
            dict(step="inspect", status="completed"), dict(step="port", status="in_progress")])
        with Api(lambda _, n: sse([update if n == 1 else message("done")], n)) as api, Editor(api, opts=("--enable","plan_tool")) as e:
            e.initialize()
            e.turn(e.start())
            frame = e.wait("turn/plan/updated")["params"]
            self.assertEqual(frame["explanation"], "Next")
            self.assertEqual(frame["plan"][1]["status"], "inProgress")
            e.complete()

    def test_plan_input(self):
        question = {**function("request_user_input", "ask", questions=[dict(
            id="choice", header="Style", question="What theme?", options=[
                dict(label="Light", description="light"), dict(label="Dark", description="dark")])]),
            "namespace": "message_user"}
        with Api(lambda _, n: sse([question if n == 1 else message("done")], n)) as api, Editor(api) as e:
            e.initialize()
            tid = e.start()
            e.turn(tid, collaborationMode={"mode": "plan", "settings": {"model": "gpt-5.5"}})
            ask = e.wait("item/tool/requestUserInput")
            self.assertEqual(ask["params"]["questions"][0]["id"], "choice")
            e.send({"id": ask["id"], "result": {"answers": {"choice": {"answers": ["Dark"]}}}})
            e.complete()
            res = next(it["output"] for it in api.requests[1]["input"]
                       if it.get("type") == "function_call_output")
            self.assertEqual(json.loads(res)["answers"]["choice"]["answers"], ["Dark"])

    def test_steer_during_sampling(self):
        started, release = threading.Event(), threading.Event()

        def respond(_, n):
            if n == 1:
                started.set()
                release.wait(10)
            return sse([message(f"reply{n}", item=f"msg{n}")], n)

        with Api(respond) as api, Editor(api) as editor:
            editor.initialize()
            tid = editor.start()
            turn = editor.turn(tid)
            try:
                self.assertTrue(started.wait(8))
                editor.call("turn/start", threadId=tid, input=content("more"), expected_error=-32600)
                editor.call("turn/steer", threadId=tid, expectedTurnId="wrong", input=content("bad"),
                            expected_error=-32602)
                result = editor.call("turn/steer", threadId=tid, expectedTurnId=turn,
                                     input=content("correction"))
                self.assertEqual(result["turnId"], turn)
            finally:
                release.set()
            editor.complete()
            self.assertEqual(len(api.requests), 2)
            self.assertEqual(api.requests[1]["input"][-1]["content"][0]["text"], "correction")

    def test_interrupt_pending_approval(self):
        call = function("exec_command", "pending", cmd="printf no > ran", justification="test",
                        sandbox_permissions="require_escalated")
        with Api(lambda _, n: sse([call if n == 1 else message("ok")], n)) as api, Editor(api) as e:
            e.initialize()
            tid = e.start(approvalPolicy="on-request")
            turn = e.turn(tid)
            req = e.wait("item/commandExecution/requestApproval")
            e.call("turn/interrupt", threadId=tid, turnId=turn)
            e.complete("interrupted")
            e.send({"id": req["id"], "result": {"decision": "accept"}})  # late answer
            e.turn(tid, "next turn")
            e.complete()
            self.assertFalse((api.ws / "ran").exists())

    def test_unloaded_history_goals_and_pagination(self):
        with Api(lambda _, n: sse([message(f"reply{n}", item=f"msg{n}")], n)) as api:
            with Editor(api) as e:
                e.initialize()
                tid = e.start()
                first = e.turn(tid)
                e.complete()
                second = e.turn(tid, "next")
                e.complete()
                goal = e.call("thread/goal/set", threadId=tid, origin="user", objective="Finish it",
                              status="paused", tokenBudget=2000)
                self.assertEqual(goal["goal"]["status"], "paused")
            with Editor(api) as e:
                e.initialize()
                saved = e.call("thread/read", threadId=tid, includeTurns=True)["thread"]
                self.assertEqual([t["id"] for t in saved["turns"]], [first, second])
                self.assertEqual(saved["status"]["type"], "notLoaded")
                self.assertEqual(e.call("thread/loaded/list")["data"], [])
                e.call("thread/resume", threadId=tid)
                self.assertEqual(e.call("thread/goal/get", threadId=tid), goal)
                self.assertTrue(e.call("thread/goal/clear", threadId=tid, origin="user")["cleared"])
                tail = e.call("thread/turns/list", threadId=tid, limit=1)
                self.assertEqual(tail["data"][0]["id"], second)
                head = e.call("thread/turns/list", threadId=tid, limit=1, cursor=tail["nextCursor"])
                self.assertEqual(head["data"][0]["id"], first)


if __name__ == "__main__":
    unittest.main(verbosity=2)
