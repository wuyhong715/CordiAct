"""Run an unmodified pinned Codex and the TS port against identical local responses.

Only the separate reference process may execute the original binary. Each run
gets a fresh git tree, credential-free HOME, and an isolated model provider.
"""
import json
import os
from pathlib import Path
import re
import unittest

from responses import Api, function, message, sse, patch

ROOT = Path(__file__).resolve().parents[1]
BIN = Path(os.environ.get("CORDIACT_BIN", ROOT / "target/debug")) / "cordiact"
REFERENCE = Path(os.environ.get("CODEX_ORACLE", "/usr/local/bin/codex"))
PATCH = "*** Begin Patch\n*** Add File: note.txt\n+Hello\n*** End Patch"
COMMAND = "printf ported"


def code(script, call_id):
    return dict(type="custom_tool_call", name="exec", namespace="functions", input=script,
                call_id=call_id, id="ct_"+call_id, status="completed")


def run_case(binary, mode):
    def model(_req, n):
        if n == 1:
            task = function("exec_command", "command", cmd=COMMAND)
            if mode == "code":
                task = code('text(await tools.exec_command({cmd:"printf ported"}))', "command")
            if mode == "denied":
                task = function("exec_command", "command", cmd="pwd",
                                sandbox_permissions="require_escalated", justification="test only")
            return sse([task], n)
        if n == 2:
            task = patch(PATCH)
            if mode == "code":
                task = code("text(await tools.apply_patch("+json.dumps(PATCH)+"))", "patch_1")
            return sse([task], n)
        if n == 3:
            return sse([message("已完成。")], n)
        raise AssertionError("unexpected extra sampling request")
    with Api(model) as api:
        engine = "gpt-6.3-astra" if mode == "code" else "gpt-5.5"
        sandbox = "read-only" if mode == "denied" else "workspace-write"
        result = api.run(binary, "exec", "--json", "-m", engine, "--sandbox", sandbox,
                         "--no-subagents", "compare")
        events = [json.loads(line.replace(str(api.ws), "<cwd>")) for line in result.stdout.splitlines()]
        for event in events:
            if event["type"] == "thread.started":
                assert re.fullmatch(r"[\da-f]{8}-[\da-f]{4}-7[\da-f]{3}-[\da-f]{4}-[\da-f]{12}", event["thread_id"])
                event["thread_id"] = "<id>"
        assert len(api.requests) == 3, result.stdout[-600:]
        request = api.requests[0]
        tools = request.get("tools") if mode != "code" else request["input"][0]["tools"]
        calls, outputs = [], []
        for i in api.requests[-1]["input"]:
            if i["type"] in ("function_call", "custom_tool_call"):
                calls.append((i["type"], i["call_id"], i["name"]))
            if i["type"] in ("function_call_output", "custom_tool_call_output"):
                assert i["id"].startswith("ctco_" if i["type"].startswith("custom") else "fco_")
                outputs.append((i["type"], i["call_id"], i["output"]))
        answer = json.dumps([entry[2] for entry in outputs], ensure_ascii=False)
        assert len(calls) == len(outputs) == 2
        assert [x[1] for x in outputs] == ["command", "patch_1"]
        if mode == "denied":
            assert "approval request failed" in answer and not (api.ws / "note.txt").exists()
        else:
            assert (api.ws / "note.txt").is_file(), (
                f"{binary.name} did not create the fixture file", result.stderr[-1400:], events, answer[-2200:])
            assert (api.ws / "note.txt").read_text() == "Hello\n"
            assert "ported" in answer
            if mode == "code":
                assert all(x[2][0]["text"].startswith("Script completed") for x in outputs)
                assert json.loads(outputs[0][2][1]["text"])["exit_code"] == 0
                assert json.loads(outputs[0][2][1]["text"])["output"] == "ported"
            else:
                assert "Success. Updated the following files:\nA note.txt\n" in outputs[1][2]
                assert "Process exited with code 0" in outputs[0][2]
        for item in api.requests:
            assert item["input"][len(request["input"])-1]["content"][0]["text"] == "compare"
        fields = ("model", "stream", "tool_choice", "parallel_tool_calls", "reasoning", "store", "include", "text")
        return {
            "events": events,
            "calls": calls,
            "receipt_kinds": [i[:2] for i in outputs],
            "request": {k: request[k] for k in fields},
            "tools": tools,
        }


class Parity(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        VERSION = json.loads((ROOT / "upstream/codex/release.json").read_text())["version"]
        cls.schema = json.loads((ROOT / "upstream/codex/tools.json").read_text())
        with Api(lambda *_: 500) as api:
            assert api.run(REFERENCE, "--version").stdout.strip() == "codex-cli "+VERSION
            assert api.run(BIN, "--version").stdout.strip().endswith("(Codex "+VERSION+" port)")

    def compare(self, mode):
        reference = run_case(REFERENCE, mode)
        current = run_case(BIN, mode)
        tools = reference.pop("tools")
        actual = current.pop("tools")
        self.assertEqual(reference, current)
        self.assertEqual(tools, self.schema["code" if mode == "code" else "direct"])
        if mode == "code":
            # The port describes its actual interpreter and only its available tools.
            self.assertEqual([s["name"] for s in tools], [s["name"] for s in actual])
            for pair in zip(tools, actual, strict=True):
                original, port = [d["tools"] for d in pair]
                self.assertEqual(original[1:], port[1:])
                if original[0]["name"] == "exec":
                    self.assertEqual(original[0]["format"], port[0]["format"])
                    self.assertIn("QuickJS", port[0]["description"])
                else:
                    self.assertEqual(original, port)
        else:
            self.assertEqual(tools,actual)

    def test_direct(self):
        self.compare("direct")

    def test_code(self):
        self.compare("code")

    def test_denied(self):
        self.compare("denied")


if __name__ == "__main__":
    unittest.main(verbosity=2)
