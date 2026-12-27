"""Runtime workspace roots, legacy sandbox policy roots and the actual filesystem."""
import json
import re
import unittest
import html

from app_server import Editor
from parity import BIN, REFERENCE
from permissions import cmd, sequence
from responses import Api, message, patch, sse


def context(api):
    env = [c["text"] for row in api.requests[-1]["input"] if row.get("role")=="user"
           for c in row.get("content",[]) if "<environment_context>" in c.get("text","")][-1]
    return [html.unescape(x).replace(str(api.tmp),"<tmp>") for part in
            re.findall(r"<workspace_roots>(.*?)</workspace_roots>",env,re.S)
            for x in re.findall(r"<root>(.*?)</root>",part,re.S)]


def mock(_req,n):
    return sse([message("done")],n)


def cli(binary):
    with Api(mock) as api:
        (api.tmp/"extra").mkdir()
        result=[]
        for mode in ["read-only","workspace-write"]:
            api.run(binary,"exec","--add-dir","../extra","--add-dir",str(api.tmp/"extra"),"-s",mode,"test")
            result.append(context(api))
        return result


def replace(binary):
    with Api(mock) as api,Editor(api,binary) as e:
        e.initialize(experimental=True)
        alt=api.tmp/"extra"
        alt.mkdir()
        sub=api.ws/"sub"
        sub.mkdir()
        result=[]
        for paths in [[str(alt)],[str(api.ws),str(alt)],[]]:
            opened=e.call("thread/start",model="gpt-5.5",cwd=str(api.ws),sandbox="workspace-write",
                          approvalPolicy="never",runtimeWorkspaceRoots=paths)
            assert opened["runtimeWorkspaceRoots"]==paths
            tid=opened["thread"]["id"]
            e.turn(tid,"hello")
            e.complete()
            before=context(api)
            e.turn(tid,"change",runtimeWorkspaceRoots=[str(sub)])
            e.complete()
            after=context(api)
            e.turn(tid,"confirm")
            e.complete()
            result.append((before,after,context(api)))
        e.call("thread/start",cwd=str(api.ws),runtimeWorkspaceRoots=["relative"],expected_error=-32600)
        return result


class Workspaces(unittest.TestCase):
    def test_editor_and_cli_match_the_release(self):
        self.assertEqual(cli(BIN), cli(REFERENCE))
        self.assertEqual(replace(BIN),replace(REFERENCE))

    def test_extra_directories_are_not_automatically_trusted(self):
        with Api(mock) as api:
            other=api.tmp/"repo & extra"
            other.mkdir()
            (other/"AGENTS.md").write_text("DO-NOT-INJECT")
            api.run(BIN,"exec","--add-dir",str(other),"hello")
            self.assertEqual(context(api),["<tmp>/project","<tmp>/repo & extra"])
            self.assertNotIn("DO-NOT-INJECT",json.dumps(api.requests))
            for bad in ["", str(other/"AGENTS.md"), str(api.codex),str(other/"missing")]:
                self.assertNotEqual(api.run(BIN,"exec","--add-dir",bad,"hello",check=False).returncode,0)
            self.assertEqual(len(api.requests),1)

    def test_cli_commands_patch_and_protected_metadata(self):
        tasks=[
            cmd("one","printf yes > created; printf no > .agents/forbidden",workdir="../extra"),
            patch("*** Begin Patch\n*** Add File: ../extra/note.txt\n+hello\n*** End Patch"),
            message("done")]
        with Api(sequence(*tasks)) as api:
            other=api.tmp/"extra"
            (other/".agents").mkdir(parents=True)
            api.run(BIN,"exec","--add-dir","../extra","-s","workspace-write",
                    "-c","sandbox_workspace_write.exclude_slash_tmp=true",
                    "-c","sandbox_workspace_write.exclude_tmpdir_env_var=true","test")
            self.assertEqual((other/"created").read_text(),"yes")
            self.assertEqual((other/"note.txt").read_text(),"hello\n")
            self.assertFalse((other/".agents/forbidden").exists())

    def test_replacement_revokes_old_writes_and_empty_releases_all(self):
        tasks=[cmd("a","printf yes > a; printf no > ../extra/b"),message("done"),
               cmd("c","printf yes > ../extra/c; printf no > d"),message("done2",item="m2"),
               cmd("e","printf no > e; printf no > ../extra/f"),message("done3",item="m3")]
        with Api(sequence(*tasks)) as api,Editor(api) as e:
            other=api.tmp/"extra"
            other.mkdir()
            e.initialize(experimental=True)
            tid=e.start()
            policy=dict(type="workspaceWrite",writableRoots=[],networkAccess=False,
                        excludeTmpdirEnvVar=True,excludeSlashTmp=True)
            e.turn(tid,"first",sandboxPolicy=policy)
            e.complete()
            e.turn(tid,"second",runtimeWorkspaceRoots=[str(other)])
            e.complete()
            restored=e.call("thread/resume",threadId=tid)
            self.assertEqual(restored["runtimeWorkspaceRoots"],[str(other)])
            self.assertEqual(restored["sandbox"]["writableRoots"],[str(other)])
            e.turn(tid,"third",runtimeWorkspaceRoots=[])
            e.complete()
            self.assertEqual((api.ws/"a").read_text(),"yes")
            self.assertEqual((other/"c").read_text(),"yes")
            for path in [other/"b", api.ws/"d",api.ws/"e",other/"f"]:
                self.assertFalse(path.exists(),str(path))

    def test_experimental_gate_and_invalid_replacement_leave_session_unchanged(self):
        with Api(mock) as api:
            with Editor(api) as e:
                e.initialize()
                e.call("thread/start",cwd=str(api.ws),runtimeWorkspaceRoots=[],expected_error=-32600)
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.start()
                e.call("thread/resume",threadId=tid,runtimeWorkspaceRoots=[str(api.ws/"missing")],
                       sandbox="danger-full-access",expected_error=-32602)
                snapshot=e.call("thread/resume",threadId=tid)
                self.assertEqual(snapshot["sandbox"]["type"],"readOnly")
                self.assertEqual(snapshot["runtimeWorkspaceRoots"],[str(api.ws)])
                self.assertFalse(api.requests)


if __name__ == "__main__":
    unittest.main(verbosity=2)
