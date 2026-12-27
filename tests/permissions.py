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


def permission_prompts(binary):
    cases = [
        {},
        dict(sandbox="workspace-write"),
        dict(sandbox="danger-full-access"),
        dict(approvalPolicy="on-request"),
        dict(approvalPolicy="on-request", sandbox="workspace-write", approvalsReviewer="auto_review"),
        dict(approvalPolicy="on-request", config={"features.exec_permission_approvals": True}),
        dict(approvalPolicy="on-request", config={**FEATURES, "features.exec_permission_approvals": True}),
        dict(approvalPolicy="on-request", config=FEATURES),
        dict(approvalPolicy="untrusted", config=FEATURES),
        dict(approvalPolicy="on-request", model="gpt-6.2-sol", approvalsReviewer="auto_review"),
    ]
    results = []
    with Api(lambda _r, n: sse([message("ok", item="m"+str(n))], n)) as api, Editor(api, binary) as e:
        e.initialize()
        for args in cases:
            tid = e.start(**args)
            e.turn(tid)
            e.complete()
            parts = [p["text"] for i in api.requests[-1]["input"] if i.get("role") == "developer"
                     for p in i.get("content", []) if p.get("text", "").startswith("<permissions instructions>")]
            assert len(parts) == 1, args
            results.append(parts[0].replace(str(api.ws), "<project>"))
    return results


class Permissions(unittest.TestCase):
    def test_resolved_permissions_match_release_prose(self):
        self.assertEqual(permission_prompts(BIN), permission_prompts(REFERENCE))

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

    def test_turn_override_matches_release_and_persists(self):
        def switch(binary):
            tasks = [cmd("write", "printf yes > allowed"), message("done"),
                     cmd("again", "printf ok > again"), message("done", item="two"),
                     cmd("deny", "printf no > rejected"), message("done", item="three")]
            with Api(sequence(*tasks)) as api, Editor(api, binary) as e:
                e.initialize()
                tid = e.start()
                rw = dict(type="workspaceWrite", writableRoots=[], networkAccess=False,
                          excludeTmpdirEnvVar=True, excludeSlashTmp=True)
                e.turn(tid, "write", sandboxPolicy=rw)
                e.complete()
                e.turn(tid, "same permissions")
                e.complete()
                e.turn(tid, "read only", sandboxPolicy=dict(type="readOnly",networkAccess=False))
                e.complete()
                return [(api.ws / name).exists() for name in ("allowed", "again", "rejected")]
        result = switch(BIN)
        self.assertEqual(result, [True, True, False])
        self.assertEqual(result, switch(REFERENCE))

    def test_bad_changes_are_atomic_and_do_not_run_the_model(self):
        with Api(sequence(cmd("check", "printf no > rejected"), message("done"))) as api, Editor(api) as e:
            e.initialize()
            tid = e.start()
            for change in [
                dict(sandboxPolicy=dict(type="externalSandbox",networkAccess="enabled")),
                dict(sandboxPolicy=dict(type="dangerFullAccess", unknown=True)),
                dict(sandboxPolicy=dict(type="workspaceWrite",writableRoots=["relative"])),
                dict(sandboxPolicy=dict(type="dangerFullAccess"),approvalPolicy="unknown"),
                dict(sandboxPolicy=dict(type="dangerFullAccess"),permissions=":read-only"),
                dict(permissions="not-a-profile",approvalsReviewer="auto_review"),
            ]:
                e.call("turn/start", threadId=tid, input=[dict(type="text", text="bad")],
                       expected_error=-32602, **change)
            self.assertEqual(api.requests, [])
            e.turn(tid)
            e.complete()
            self.assertFalse((api.ws/"rejected").exists())
            data=e.call("thread/resume",threadId=tid)
            self.assertEqual(data["sandbox"], {"type":"readOnly","networkAccess":False})
            self.assertEqual(data["approvalsReviewer"], "user")
            self.assertEqual(data["approvalPolicy"], "never")

    def test_change_revokes_grants_and_old_pty(self):
        wait = cmd("old", "read -r word; printf ok > leak", tty=True, yield_time_ms=150)
        feed = function("write_stdin","write",session_id=1,chars="yes\\n",yield_time_ms=2000)
        tasks = [request("."), wait, message("first"), feed,
                 cmd("after", "printf no > leaked"), message("second",item="last")]
        with Api(sequence(*tasks)) as api, Editor(api) as e:
            e.initialize()
            tid = e.start(approvalPolicy="on-request", config=FEATURES)
            e.turn(tid)
            req = e.wait("item/permissions/requestApproval")
            e.send({"id":req["id"],"result":{"permissions":req["params"]["permissions"],"scope":"session"}})
            e.complete()
            self.assertIn("session ID", reply(api, "old")["output"])
            e.turn(tid, "change", permissions=":read-only", approvalsReviewer="guardian_subagent")
            e.complete()
            self.assertFalse((api.ws/"leak").exists())
            self.assertFalse((api.ws/"leaked").exists())
            data = e.call("thread/resume",threadId=tid)
            self.assertEqual(data["approvalsReviewer"],"auto_review")
            self.assertEqual(data["activePermissionProfile"]["id"],":read-only")

    def test_subdirectory_policy_survives_roundtrip_and_invalid_changes(self):
        tasks = [cmd("named", "printf yes > out/allowed; printf no > rejected"), message("first"),
                 cmd("echo", "printf no > rejected"), message("second", item="two"),
                 cmd("legacy", "printf ok > extra"), message("third",item="three")]
        with Api(sequence(*tasks)) as api:
            (api.ws/"out").mkdir()
            with (api.codex/"config.toml").open("a") as f:
                f.write('\n[permissions.limited]\nextends=":read-only"\n'
                        '[permissions.limited.filesystem]\n":workspace_roots"={"out"="write"}\n')
            with Editor(api) as e:
                e.initialize()
                tid = e.start()
                e.turn(tid, permissions="limited")
                e.complete()
                self.assertEqual((api.ws/"out/allowed").read_text(),"yes")
                self.assertFalse((api.ws/"rejected").exists())
                data=e.call("thread/resume",threadId=tid)
                e.turn(tid, sandboxPolicy=data["sandbox"])
                e.complete()
                self.assertFalse((api.ws/"rejected").exists())
                data=e.call("thread/resume",threadId=tid,permissions=":workspace",approvalPolicy="never")
                self.assertEqual(data["activePermissionProfile"]["id"], ":workspace")
                e.turn(tid)
                e.complete()
                self.assertEqual((api.ws/"extra").read_text(),"ok")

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


class SavedSelections(unittest.TestCase):
    def test_release_persists_model_turn_and_explicit_update(self):
        def run(binary, update):
            with Api(lambda req,n:sse([message("ok")],n)) as api:
                with Editor(api,binary) as e:
                    e.initialize(experimental=True)
                    tid=e.start()
                    e.turn(tid,"hello",effort="high",summary="concise",serviceTier="flex")
                    e.complete()
                    if update:
                        e.call("thread/settings/update",threadId=tid,model="gpt-5.4",
                               effort="medium",approvalPolicy="on-request",permissions=":workspace")
                    else:
                        e.call("thread/shellCommand",threadId=tid,command="printf direct")
                        e.complete()
                with Editor(api,binary) as e:
                    e.initialize(experimental=True)
                    fork=e.call("thread/fork",threadId=tid)
                    saved=e.call("thread/resume",threadId=tid)
                    e.turn(tid,"again")
                    e.complete()
                    keys=["model","reasoningEffort","approvalPolicy","approvalsReviewer","serviceTier"]
                    def settings(r):
                        return [r.get(k) for k in keys]+[r["sandbox"]["type"]]
                    return [settings(fork),settings(saved),saved["collaborationMode"],
                            api.requests[-1]["reasoning"],api.requests[-1].get("service_tier")]
        for update in [False, True]:
            with self.subTest(update=update):
                self.assertEqual(run(BIN,update),run(REFERENCE,update))

    def test_shell_only_uses_repository_defaults(self):
        def run(binary):
            with Api(None) as api:
                with Editor(api,binary) as e:
                    e.initialize()
                    tid=e.start()
                    e.call("thread/shellCommand",threadId=tid,command="printf direct")
                    e.complete()
                with Editor(api,binary) as e:
                    e.initialize()
                    r=e.call("thread/resume",threadId=tid)
                    return r["sandbox"]["type"],r["approvalPolicy"]
        self.assertEqual(run(BIN),run(REFERENCE))

    def test_real_write_is_refused_after_restart_and_after_explicit_override(self):
        for initial, override in [("read-only",{}),("workspace-write",{"sandbox":"read-only"})]:
            with self.subTest(initial=initial),Api(sequence(message("done"),
                    cmd("write","printf changed > model-result"), message("done",item="two"))) as api:
                with Editor(api) as e:
                    e.initialize()
                    tid=e.start(sandbox=initial)
                    e.turn(tid)
                    e.complete()
                with Editor(api) as e:
                    e.initialize()
                    reply=e.call("thread/resume",threadId=tid,**override)
                    self.assertEqual(reply["sandbox"]["type"],"readOnly")
                    e.turn(tid)
                    e.complete()
                    self.assertFalse((api.ws/"model-result").exists())

    def test_turn_only_service_tier_does_not_survive_restart(self):
        with Api(lambda req,n:sse([message("ok")],n)) as api:
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.start()
                e.turn(tid,serviceTierForTurn="flex")
                e.complete()
                self.assertEqual(api.requests[-1]["service_tier"],"flex")
            with Editor(api) as e:
                e.initialize()
                e.call("thread/resume",threadId=tid)
                e.turn(tid)
                e.complete()
                self.assertNotIn("service_tier",api.requests[-1])


class ProjectDefaults(unittest.TestCase):
    def test_policy_matches_the_release(self):
        def settings(binary, trust):
            with Api(None) as api:
                cfg=api.codex/"config.toml"
                base=cfg.read_text().split("[projects.")[0]
                if trust:
                    base+=f'[projects."{api.ws}"]\ntrust_level = "{trust}"\n'
                cfg.write_text(base)
                with Editor(api,binary) as e:
                    e.initialize()
                    def read(**overrides):
                        r=e.call("thread/start",cwd=str(api.ws),**overrides)
                        return r["approvalPolicy"],r["sandbox"]["type"],r["approvalsReviewer"]
                    return read(),read(approvalPolicy="never",sandbox="read-only")
        for trust in ["trusted",None,"untrusted"]:
            with self.subTest(trust=trust):
                self.assertEqual(settings(BIN,trust),settings(REFERENCE,trust))

    def test_non_interactive_untrusted_edits_are_declined(self):
        for tool in [cmd("blocked","printf hello > file"),patch("*** Begin Patch\n*** Add File: file\n+hello\n*** End Patch")]:
            with Api(sequence(tool,message("ok"))) as api:
                config=api.codex/"config.toml"
                config.write_text(config.read_text().replace('"trusted"','"untrusted"'))
                api.run(BIN,"exec","test")
                self.assertFalse((api.ws/"file").exists())
                self.assertEqual(len(api.requests),2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
