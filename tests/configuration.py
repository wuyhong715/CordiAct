"""Compare the v2 config editor and file revision rules to the pinned app-server."""
import hashlib
import json
import tomllib
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, message, sse
from skills import skill, documents


def mock(_req, n):
    return sse([message("done")], n)


def version(value):
    raw = json.dumps(value, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    return "sha256:" + hashlib.sha256(raw.encode()).hexdigest()


def edit(key, value, merge="replace"):
    return dict(keyPath=key, value=value, mergeStrategy=merge)


def scenario(binary):
    with Api(mock) as api, Editor(api, binary, opts=("-c",'model_reasoning_effort="low"')) as e:
        path = api.codex/"config.toml"
        e.initialize()
        initial = e.call("config/read", includeLayers=True, cwd=str(api.ws))
        layers = [r for r in initial["layers"] if r["name"]["type"] in ("user", "sessionFlags")]
        assert [r["name"]["type"] for r in layers] == ["sessionFlags", "user"]
        assert layers[1]["name"]["file"] == str(path)
        assert layers[1]["version"] == version(tomllib.loads(path.read_text()))
        assert initial["origins"]["model"]["version"] == layers[1]["version"]
        assert initial["origins"]["model_reasoning_effort"]["version"] == layers[0]["version"]
        assert e.call("configRequirements/read")["requirements"] is None
        result = []
        latest = layers[1]["version"]
        for edits in [
            [edit("model", "fixture-model")],
            [edit("model_reasoning_effort", "medium")],
            [edit("features", {"memories":False}, "upsert")],
            [edit("features", {"multi_agent":True}, "upsert")],
            [edit("features.memories",None)],
            [edit("model",None)],
            [edit("model", "gpt-5.5"), edit("model_reasoning_effort","high")],
        ]:
            method = "config/value/write" if len(edits)==1 else "config/batchWrite"
            args = edits[0] if len(edits)==1 else dict(edits=edits)
            reply = e.call(method, **args, expectedVersion=latest, filePath=str(path))
            contents = tomllib.loads(path.read_text())
            assert reply["filePath"] == str(path)
            latest = reply["version"]
            assert latest == version(contents)
            effective = e.call("config/read", excludeOrigins=True)
            assert effective["origins"] == {} and effective.get("layers") is None
            result.append((reply["status"], reply["overriddenMetadata"],
                           effective["config"].get("model"),
                           effective["config"]["model_reasoning_effort"],
                           contents.get("features")))
        before = path.read_bytes()
        for params in [
            {**edit("model", "stale"), "expectedVersion":layers[1]["version"]},
            {**edit("model", "misplaced"), "filePath":str(api.ws/"forbidden.toml")},
            edit("model", {"invalid":"type"}),
            edit("foo..bar", "broken"),
        ]:
            err=e.call("config/value/write",expected_error=-32600,**params)
            result.append(err["data"]["config_write_error_code"])
            assert path.read_bytes()==before
        assert not (api.ws/"forbidden.toml").exists()
        return result


class Configuration(unittest.TestCase):
    def test_version_origins_validation_and_overrides_match_release(self):
        self.assertEqual(scenario(BIN),scenario(REFERENCE))

    def test_out_of_date_edits_do_not_overwrite_another_editor(self):
        with Api(mock) as api, Editor(api) as e, Editor(api) as second:
            e.initialize()
            second.initialize()
            cfg=api.codex/"config.toml"
            original="# keep the comment\n"+cfg.read_text()
            cfg.write_text(original.replace('model = "gpt-5.5"','model = "gpt-5.5" # line note'))
            old = second.call("config/read",includeLayers=True)["origins"]["model"]["version"]
            first=e.call("config/batchWrite",expectedVersion=old,
                         edits=[edit("model","gpt-5.4"),edit('projects."/tmp/p.x".trust_level',"untrusted")])
            self.assertNotEqual(first["version"],old)
            body=cfg.read_text()
            self.assertIn("# keep the comment",body)
            self.assertIn("# line note",body)
            self.assertEqual(tomllib.loads(body)["projects"]["/tmp/p.x"]["trust_level"],"untrusted")
            self.assertEqual(cfg.stat().st_mode & 0o077,0)
            stale=second.call("config/value/write",expectedVersion=old,
                              **edit("model","old"),expected_error=-32600)
            self.assertEqual(stale["data"]["config_write_error_code"],"configVersionConflict")
            invalid=second.call("config/batchWrite",edits=[
                edit("model","not-committed"),edit("sandbox_mode","not-valid")],expected_error=-32600)
            self.assertEqual(invalid["data"]["config_write_error_code"],"configValidationError")
            self.assertEqual(body,cfg.read_text())
            e.call("config/value/write",keyPath="abc",value=True,mergeStrategy="other",expected_error=-32602)
            self.assertFalse(api.requests)

    def test_redaction_and_project_boundary(self):
        with Api(mock) as api:
            cfg=api.codex/"config.toml"
            cfg.write_text(cfg.read_text()+'\n[model_providers.fixture.http_headers]\nX-Test="PRIVATEHEADER"\n'
                           '[mcp_servers.local]\ncommand="false"\nenabled=false\nargs=["PRIVATEARG"]\n'
                           '[mcp_servers.local.env]\nTOKEN="PRIVATEENV"\n')
            (api.ws/".codex").mkdir()
            (api.ws/".codex/config.toml").write_text('model="PROJECT-OVERRIDE"\n')
            with Editor(api) as e:
                e.initialize()
                r=e.call("config/read",includeLayers=True,cwd=str(api.ws))
                self.assertNotIn("PRIVATE",json.dumps(r))
                self.assertNotIn("PROJECT-OVERRIDE",json.dumps(r))
                self.assertEqual(r["config"]["model_provider"],"fixture")
                self.assertEqual(r["config"]["model_providers"]["fixture"]["base_url"],api.url)
                self.assertIn("PRIVATEHEADER",cfg.read_text())
                self.assertIn("PRIVATEENV",cfg.read_text())

    def test_hot_reload_is_bounded_and_next_session_uses_the_new_defaults(self):
        with Api(mock) as api, Editor(api) as e:
            path=skill(api)
            e.initialize()
            active=e.start()
            e.call("config/batchWrite",reloadUserConfig=True,edits=[
                edit("skills.config",[{"name":"testing","enabled":False}]),
                edit("model","gpt-5.4"),edit("sandbox_mode","workspace-write")])
            e.wait("skills/changed")
            e.turn(active,"use $testing here")
            e.complete()
            self.assertEqual(api.requests[-1]["model"],"gpt-5.5")
            self.assertFalse(documents(api.requests[-1],path))
            opened = e.call("thread/start",cwd=str(api.ws))
            self.assertEqual(opened["model"],"gpt-5.4")
            self.assertEqual(opened["sandbox"]["type"],"workspaceWrite")
            self.assertEqual(e.call("thread/resume",threadId=active)["sandbox"]["type"],"readOnly")
            self.assertEqual(len(api.requests),1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
