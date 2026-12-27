"""Exercise actual sandbox boundaries in temporary, credential-free workspaces."""
import json
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, function, message, patch, sse


def request(*paths, network=False):
    perms = {"file_system": {"write": list(paths)}}
    if network:
        perms["network"] = {"enabled": True}
    return {**function("request_permissions", "grant", reason="write the result",
                       permissions=perms), "namespace": "permissions"}


def cmd(name, command, **kw):
    return function("exec_command", name, cmd=command, **kw)


def reply(api, key):
    return next(i for i in api.requests[-1]["input"]
                if i.get("call_id") == key and i["type"].endswith("output"))


def sequence(*tasks):
    def model(_, n):
        if n > len(tasks):
            raise AssertionError(f"unexpected request #{n}")
        return sse([tasks[n-1]], n)
    return model


def discover(binary):
    find = dict(type="tool_search_call", execution="client", arguments={"query":"request_permissions"},
                id="tsc_1", call_id="find", status="completed")
    with Api(sequence(find, request("."), message("done"))) as api:
        api.run(binary, "exec", "--json", "--enable", "request_permissions_tool",
                "--enable", "exec_permission_approvals", "--no-subagents", "try permissions")
        shell = next(t for t in api.requests[0]["tools"] if t.get("name") == "exec_command")
        tools = reply(api, "find")["tools"]
        tool = next(t for t in tools if t.get("name") == "permissions")
        return shell, tool, json.loads(reply(api, "grant")["output"])


FEATURES = {"features.request_permissions_tool": True}


class Permissions(unittest.TestCase):
    def test_official_search_and_noninteractive_denial(self):
        result = discover(BIN)
        self.assertEqual(result[2], {"permissions":{"file_system":None, "network":None}, "scope":"turn"})
        self.assertEqual(result, discover(REFERENCE))

    def test_subset_and_turn_expiry(self):
        tasks = [
            request("allowed", "other", network=True),
            cmd("check", "printf yes > allowed/one; printf no > other/two"),
            patch("*** Begin Patch\n*** Add File: allowed/note.txt\n+ok\n*** End Patch"),
            message("done"), cmd("later", "printf no > allowed/late"), message("finished", item="last"),
        ]
        with Api(sequence(*tasks)) as api, Editor(api) as e:
            allowed = api.ws / "allowed"
            other = api.ws / "other"
            allowed.mkdir()
            other.mkdir()
            e.initialize()
            tid = e.start(approvalPolicy="on-request", config=FEATURES)
            e.turn(tid)
            req = e.wait("item/permissions/requestApproval")
            offered = req["params"]["permissions"]
            self.assertEqual(offered["fileSystem"]["write"], [str(allowed), str(other)])
            self.assertTrue(offered["network"]["enabled"])
            grant = {"fileSystem":{"write":[str(allowed)]}}
            e.send({"id": req["id"], "result":{"permissions":grant, "scope":"turn"}})
            e.complete()
            result = json.loads(reply(api, "grant")["output"])
            self.assertEqual(result["permissions"]["file_system"]["write"], [str(allowed)])
            self.assertIsNone(result["permissions"]["network"])
            self.assertEqual((allowed / "one").read_text(), "yes")
            self.assertFalse((other / "two").exists())
            self.assertEqual((allowed / "note.txt").read_text(), "ok\n")
            e.turn(tid, "check expiry")
            e.complete()
            self.assertFalse((allowed / "late").exists())
            self.assertIn("Process exited with code 1", reply(api, "later")["output"])

    def test_session_grant_stays_in_thread_only(self):
        tasks = [request("."), message("done"), cmd("reuse", "printf ok > allowed"),
                 message("done", item="two"), cmd("new", "printf no > leak"),
                 message("done", item="three"), cmd("resume", "printf no > leaked"),
                 message("done", item="four")]
        with Api(sequence(*tasks)) as api:
            with Editor(api) as e:
                e.initialize()
                tid = e.start(approvalPolicy="on-request", config=FEATURES)
                e.turn(tid)
                req = e.wait("item/permissions/requestApproval")
                grant = req["params"]["permissions"]
                e.send({"id": req["id"], "result":{"permissions":grant, "scope":"session"}})
                e.complete()
                e.turn(tid, "same thread")
                e.complete()
                self.assertEqual((api.ws / "allowed").read_text(), "ok")
                e.turn(e.start(approvalPolicy="on-request", config=FEATURES), "different thread")
                e.complete()
                self.assertFalse((api.ws / "leak").exists())
            with Editor(api) as e:
                e.initialize()
                e.call("thread/resume", threadId=tid, config=FEATURES, approvalPolicy="on-request",
                       sandbox="read-only")
                e.turn(tid, "after restart")
                e.complete()
                self.assertFalse((api.ws / "leaked").exists())

    def test_client_cannot_grant_unrequested_authority(self):
        with Api(sequence(request("output"), cmd("check", "printf no > other"), message("done"))) as api, Editor(api) as e:
            (api.ws / "output").mkdir()
            e.initialize()
            tid = e.start(approvalPolicy="on-request", config=FEATURES)
            e.turn(tid)
            req = e.wait("item/permissions/requestApproval")
            grant = {"fileSystem":{"write":[str(api.ws)]},"network":{"enabled":True}}
            e.send({"id":req["id"],"result":{"permissions":grant, "scope":"session"}})
            e.complete()
            self.assertFalse((api.ws / "other").exists())
            result = json.loads(reply(api, "grant")["output"])
            self.assertIsNone(result["permissions"]["network"])
            self.assertNotIn(str(api.ws), (result["permissions"]["file_system"] or {}).get("write", []))

    def test_single_command_overlay(self):
        tasks = [cmd("extra", "printf ok > one", sandbox_permissions="with_additional_permissions",
                     additional_permissions={"file_system":{"write":["."]}}),
                 cmd("plain", "printf no > two"), message("done")]
        with Api(sequence(*tasks)) as api, Editor(api) as e:
            e.initialize()
            tid = e.start(approvalPolicy="on-request", config={"features.exec_permission_approvals":True})
            e.turn(tid)
            frame = e.wait("item/commandExecution/requestApproval")
            self.assertIn(str(api.ws), frame["params"]["reason"])
            self.assertEqual(frame["params"]["itemId"], "extra")
            e.send({"id":frame["id"], "result":{"decision":"accept"}})
            e.complete()
            self.assertEqual((api.ws / "one").read_text(), "ok")
            self.assertFalse((api.ws / "two").exists())

    def test_named_profile(self):
        tasks = [cmd("limited", "printf yes > out/allowed; printf no > rejected"), message("done")]
        with Api(sequence(*tasks)) as api:
            (api.ws / "out").mkdir()
            with (api.codex / "config.toml").open("a") as f:
                f.write('''
[permissions.limited]
description = "Output folder"
extends = ":read-only"
[permissions.limited.filesystem]
":workspace_roots" = { "out" = "write" }
[permissions.limited.network]
enabled = false
''')
            result = api.run(BIN,"doctor","--json","--permission-profile","limited")
            permissions = json.loads(result.stdout)["permissions"]
            self.assertEqual(permissions["active"]["extends"], ":read-only")
            self.assertEqual(permissions["writable_roots"], [str(api.ws/"out")])
            with Editor(api) as e:
                e.initialize()
                entries = e.call("permissionProfile/list")["data"]
                self.assertTrue(any(p["id"] == "limited" for p in entries))
                tid = e.start(sandbox=None, permissions="limited")
                e.turn(tid)
                e.complete()
            self.assertEqual((api.ws / "out/allowed").read_text(), "yes")
            self.assertFalse((api.ws / "rejected").exists())
            self.assertNotEqual(api.run(BIN, "doctor", "--permission-profile", "unknown", check=False).returncode, 0)
            self.assertNotEqual(api.run(BIN, "doctor", "-s", "workspace-write",
                               "--permission-profile", "limited", check=False).returncode, 0)

    def test_named_config_and_no_silent_network_expansion(self):
        with Api(None) as api:
            config = api.codex / "config.toml"
            config.write_text('default_permissions="limited"\n' + config.read_text() +
                              '\n[permissions.limited]\nextends=":read-only"\n')
            p = json.loads(api.run(BIN, "doctor", "--json").stdout)
            self.assertEqual(p["permissions"]["active"]["id"], "limited")
            self.assertEqual(p["sandbox"], "read-only")
            with config.open("a") as f:
                f.write('\n[permissions.limited.network]\nenabled=true\n[permissions.limited.network.domains]\n"example.org"="allow"\n')
            p = api.run(BIN, "doctor", "--json", check=False)
            self.assertNotEqual(p.returncode, 0)
            self.assertIn("proxy", p.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
