"""Codex local/empty execution environments and sticky thread settings."""
import json
import unittest

from app_server import Editor
from parity import BIN, REFERENCE, PATCH, code
from permissions import sequence, cmd
from responses import Api, function, message, patch, sse


def mock(req,n):
    return sse([message("done",item=f"m{n}")],n)


def clean(api, value):
    return json.dumps(value,ensure_ascii=False,sort_keys=True).replace(str(api.tmp),"<tmp>")


def disabled(binary):
    tasks=[cmd("a","printf no > denied"),patch(PATCH,"b"),
           function("view_image","c",path="/does-not-exist"),
           function("write_stdin","d",session_id=1,chars="ignored"),message("done")]
    with Api(sequence(*tasks)) as api,Editor(api,binary) as e:
        (api.codex/"AGENTS.md").write_text("PERSONAL-HINT")
        (api.ws/"AGENTS.md").write_text("PROJECT-HINT")
        e.initialize(experimental=True)
        start=e.call("thread/start",model="gpt-5.5",cwd=str(api.ws),sandbox="workspace-write",
                     approvalPolicy="never",environments=[],runtimeWorkspaceRoots=[str(api.ws)])
        tid=start["thread"]["id"]
        e.turn(tid,"go")
        e.complete()
        assert not (api.ws/"denied").exists() and not (api.ws/"note.txt").exists()
        body=clean(api,api.requests[0]["input"])
        assert "<cwd>" not in body and "PERSONAL-HINT" in body and "PROJECT-HINT" not in body
        outputs=[x["output"] for x in api.requests[-1]["input"] if "output" in x]
        assert outputs==["No execution environment is selected for this turn."]*4,outputs
        return (start["runtimeWorkspaceRoots"],start["thread"]["environments"],
                clean(api,start["instructionSources"]),outputs)


def switching(binary):
    with Api(mock) as api,Editor(api,binary) as e:
        e.initialize(experimental=True)
        root=str(api.ws)
        local=dict(environmentId="local",cwd=root)
        tid=e.start(environments=[])
        cases=[{},dict(cwd=root),dict(environments=[]),{},dict(approvalPolicy="never"),
               dict(environments=[{**local,"runtimeWorkspaceRoots":[]}]),dict(environments=[local])]
        seen=[]
        for args in cases:
            e.turn(tid,**args)
            e.complete()
            seen.append(e.call("thread/read",threadId=tid)["thread"]["environments"])
        assert e.call("thread/settings/update",threadId=tid,environments=[],
                      model="gpt-5.4",effort="low",summary="concise")=={}
        e.turn(tid)
        e.complete()
        settings=[f["params"]["threadSettings"] for f in e.frames
                  if f.get("method")=="thread/settings/updated"][-1]
        last=api.requests[-1]
        assert last["model"]=="gpt-5.4" and last["reasoning"]["summary"]=="concise"
        return clean(api,[seen,last["reasoning"],[settings[k] for k in
                     ("environments","effort","model","summary","approvalPolicy")]])


def sources(binary):
    with Api(mock) as api,Editor(api,binary) as e:
        e.initialize(experimental=True)
        sub=api.ws/"sub"
        sub.mkdir()
        (api.codex/"AGENTS.md").write_text("USER-MARKER")
        (api.ws/"AGENTS.md").write_text("PARENT-MARKER")
        (sub/"AGENTS.md").write_text("SHADOWED")
        (sub/"AGENTS.override.md").write_text("CHILD-MARKER")
        opened=e.call("thread/start",model="gpt-5.5",cwd=str(sub))
        e.turn(opened["thread"]["id"])
        e.complete()
        parts=[c["text"] for item in api.requests[0]["input"] if item.get("role")=="user"
               for c in item.get("content",[]) if "<INSTRUCTIONS>" in c.get("text","")]
        assert "PARENT-MARKER" in str(parts) and "CHILD-MARKER" in str(parts)
        return clean(api,[opened["instructionSources"],parts])


class Environments(unittest.TestCase):
    def test_no_selection_matches_release(self):
        self.assertEqual(disabled(BIN),disabled(REFERENCE))

    def test_sticky_selection_and_thread_settings(self):
        self.assertEqual(switching(BIN),switching(REFERENCE))

    def test_instruction_sources_and_parent_repository_trust(self):
        self.assertEqual(sources(BIN),sources(REFERENCE))

    def test_nested_repository_and_explicit_distrust(self):
        with Api(mock) as api:
            child=api.ws/"sub"
            child.mkdir()
            (child/"AGENTS.md").write_text("do-not-inject")
            (child/".git").mkdir()
            with Editor(api) as e:
                e.initialize()
                self.assertEqual(e.call("thread/start",cwd=str(child))["instructionSources"],[])
            (child/".git").rmdir()
            with (api.codex/"config.toml").open("a") as f:
                f.write(f'\n[projects."{child}"]\ntrust_level="untrusted"\n')
            with Editor(api) as e:
                e.initialize()
                self.assertEqual(e.call("thread/start",cwd=str(child))["instructionSources"],[])

    def test_restart_and_code_mode_keep_no_environment(self):
        task=code("text(await tools.apply_patch("+json.dumps(PATCH)+"))","nested")
        with Api(sequence(message("first"),task,message("last"))) as api:
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.start()
                e.turn(tid,"first")
                e.complete()
                e.call("thread/settings/update",threadId=tid,environments=[])
                self.assertEqual(e.call("thread/read",threadId=tid)["thread"]["environments"],[])
            with Editor(api) as e:
                e.initialize(experimental=True)
                restored=e.call("thread/resume",threadId=tid,sandbox="workspace-write")
                self.assertEqual(restored["thread"]["environments"],[])
                self.assertEqual(restored["runtimeWorkspaceRoots"],[])
                e.turn(tid,"test",model="gpt-6.3-astra")
                e.complete()
                self.assertFalse((api.ws/"note.txt").exists())
                self.assertIn("No execution environment",clean(api,api.requests[-1]["input"][-1]))

    def test_bad_selection_cannot_enable_execution_or_change_settings(self):
        with Api(mock) as api:
            with Editor(api) as e:
                e.initialize()
                e.call("thread/start",environments=[],expected_error=-32600)
                e.call("thread/settings/update",threadId="x",model="changed",expected_error=-32600)
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.start(environments=[])
                local=dict(environmentId="local",cwd=str(api.ws))
                for invalid in [[local,local],[{"environmentId":"local"}],
                                [{**local,"environmentId":"remote"}],[{**local,"runtimeWorkspaceRoots":["relative"]}]]:
                    e.call("thread/settings/update",threadId=tid,environments=invalid,
                           model="changed",expected_error=-32600)
                e.call("turn/start",threadId=tid,input=[dict(type="localImage",path="private")],expected_error=-32600)
                e.call("thread/settings/update",threadId=tid,environments=[local],summary="invalid",expected_error=-32600)
                current=e.call("thread/read",threadId=tid)["thread"]
                self.assertEqual(current["environments"],[])
                self.assertEqual(current["model"],"gpt-5.5")
                self.assertFalse(api.requests)


if __name__=="__main__":
    unittest.main(verbosity=2)
