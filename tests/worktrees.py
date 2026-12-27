"""Desktop-compatible Git checkout allocation, owner records, permissions and resume."""
import json
import re
import subprocess
import unittest
from pathlib import Path

from parity import BIN, REFERENCE
from responses import Api, function, sse
from tui import Tty, reply, users


def git(api, *args):
    return subprocess.run(["git","-c","user.name=fixture","-c","user.email=tests@localhost",*args],
                          cwd=api.ws,env=api.env,capture_output=True,text=True,check=True).stdout.strip()


def source(api):
    sub = api.ws / "sub"
    sub.mkdir()
    (sub / "file").write_text("committed")
    (api.ws / "AGENTS.md").write_text("checkout-policy")
    git(api,"add",".")
    git(api,"commit","-qm","init")
    (sub / "file").write_text("unsaved")
    (api.ws / "untracked").write_text("source-only")
    return sub


def owner(api, thread):
    for path in (api.ws / ".git/worktrees").glob("*/codex-thread.json"):
        if json.loads(path.read_text()) == {"version":1,"ownerThreadId":thread}:
            return Path((path.parent / "gitdir").read_text().strip()).parent
    raise AssertionError("missing checkout owner " + thread)


def start(api, binary, *args):
    p = api.run(binary,"exec","--json",*args)
    rows = [json.loads(line) for line in p.stdout.splitlines()]
    assert rows[0]["type"] == "thread.started", rows
    return rows[0]["thread_id"], rows


def probe(binary):
    def model(req,n):
        if n in [1,3]:
            return sse([function("exec_command","cmd"+str(n),cmd="pwd; cat file; printf change > written")],n)
        return reply(req,n)
    with Api(model) as api:
        sub = source(api)
        original, rows = start(api,binary,"-C",str(sub),"--worktree","first")
        tree = owner(api,original)
        assert re.fullmatch("[0-9a-f]{4}/project",tree.relative_to(api.codex/"worktrees").as_posix())
        assert git(api,"-C",str(tree),"rev-parse","HEAD")==git(api,"rev-parse","HEAD")
        assert git(api,"-C",str(tree),"branch","--show-current")==""
        assert (tree/"sub/file").read_text()=="committed" and not (tree/"untracked").exists()
        assert (sub/"file").read_text()=="unsaved" and not (sub/"written").exists()
        assert (tree/"sub/written").read_text()=="change",rows
        assert "checkout-policy" in str(users(api.requests[0]))
        again, resumed = start(api,binary,"resume",original,"second")
        assert again==original
        for result in [rows,resumed]:
            cmd = next(r["item"] for r in result if r["type"]=="item.completed" and
                       r["item"]["type"]=="command_execution")
            assert cmd["exit_code"]==0 and str(tree/"sub")+"\ncommitted" in cmd["aggregated_output"],cmd
        forked, more = start(api,binary,"--worktree","fork",original,"third")
        second = owner(api,forked)
        assert second!=tree and not (second/"sub/written").exists()
        text=users(api.requests[-1])
        assert "second" in text and "third" in text and f"<cwd>{second}/sub</cwd>" in str(text)
        silent, output = start(api,binary,"--worktree","fork",original)
        assert owner(api,silent) not in [tree,second]
        assert len(api.requests)==5
        return [[row["type"] for row in group] for group in [rows,resumed,more,output]]


class Worktrees(unittest.TestCase):
    def test_compare_checkout_resume_and_fork(self):
        self.assertEqual(probe(BIN),probe(REFERENCE))

    def test_host_configuration_and_cli_override(self):
        for binary in [BIN,REFERENCE]:
            with self.subTest(binary=binary), Api(reply) as api:
                source(api)
                with (api.codex/"config.toml").open("a") as f:
                    f.write(f'\n[desktop]\ngit-worktree-root = "{api.tmp}/my checkouts"\n')
                tid,_=start(api,binary,"--worktree","-c",f'desktop.git-worktree-root="{api.tmp}/override"',"first")
                self.assertEqual(owner(api,tid).parent.parent,api.tmp/"my checkouts")
                self.assertFalse((api.tmp/"override").exists())

    def test_reject_explicit_distrust_and_invalid_combinations(self):
        for binary in [BIN,REFERENCE]:
            with self.subTest(binary=binary), Api(None) as api:
                source(api)
                for args in [["--ephemeral"],["--ignore-user-config"],["review","--uncommitted"],
                             ["resume","--last","query"],["fork","no-such-owner"]]:
                    self.assertNotEqual(api.run(binary,"exec","--worktree",*args,check=False).returncode,0)
                config=api.codex/"config.toml"
                config.write_text(config.read_text().replace('"trusted"','"untrusted"'))
                self.assertNotEqual(api.run(binary,"exec","--worktree","query",check=False).returncode,0)
                self.assertFalse((api.ws/".git/worktrees").exists())
                self.assertFalse(api.requests)

    def test_private_parent_and_sibling_are_hidden(self):
        for sandbox in ["read-only","workspace-write"]:
            with self.subTest(sandbox=sandbox), Api(reply) as api:
                source(api)
                first,_ = start(api,BIN,"--worktree","first")
                sibling=owner(api,first)
                (sibling/"marker").write_text("sibling")
                second,_ = start(api,BIN,"--worktree","second")
                target=owner(api,second)
                (api.codex/"private").write_text("private")
                for cwd in [target,target/"sub"]:
                    script=(f'pwd; cat "{target}/sub/file"; '
                            f'for x in "{api.codex}/config.toml" "{api.codex}/private" "{sibling}/marker"; '
                            'do if test -r "$x"; then echo LEAK; fi; done; '
                            'if touch written; then echo WRITE; fi')
                    p = api.run(BIN,"-C",str(cwd),"sandbox","-P",
                                ":workspace" if sandbox=="workspace-write" else ":read-only",
                                "--","/bin/bash","-c",script)
                    self.assertEqual(p.stdout,f"{cwd}\ncommitted"+("WRITE\n" if sandbox=="workspace-write" else ""))
                self.assertEqual((api.codex/"private").read_text(),"private")

    def test_terminal_picker_forks_and_binds(self):
        with Api(reply) as api:
            source(api)
            with Tty(api) as ui:
                ui.expect("开始编程对话")
                ui.send("first\r")
                ui.expect("中文回答1")
                ui.idle()
                ui.send("/worktree\r")
                ui.expect("继续当前对话")
                ui.send("\r")
                ui.expect("工作目录已切换")
                ui.send("second\r")
                ui.expect("中文回答2")
                ui.exit()
            self.assertIn("first", users(api.requests[-1]))
            tree=owner(api,api.requests[-1]["prompt_cache_key"])
            self.assertIn(f"<cwd>{tree}</cwd>",str(users(api.requests[-1])))


if __name__=="__main__":
    unittest.main(verbosity=2)
