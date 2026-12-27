"""Behavioral comparisons for the release CLI, in throwaway homes."""
import json
import subprocess
import unittest

from parity import BIN, REFERENCE, ROOT
from responses import Api, message, sse


def reply(_, i):
    return sse([message("answer",item=f"item{i}")],i)


def sample(request):
    return [request.get(k) for k in ("model","reasoning","text","service_tier")]+[
        [tool for tool in request.get("tools",[]) if tool.get("type")=="web_search"],
        request["input"][-1]["content"]]


def cases(binary):
    with Api(reply) as api:
        def run(*args,input=""):
            p=api.run(binary,"exec","--json",*args,input=input)
            return [json.loads(row) for row in p.stdout.splitlines()]
        start=run("--effort","low","--reasoning-summary","concise","--web-search","indexed",
            "--verbosity","high","--service-tier","fast","--thread-source","example",
            "check",input="line 1\r\n中文\n\n")
        tid=start[0]["thread_id"]
        fork=run("fork",tid)
        assert [f["type"] for f in fork]==["thread.started"] and fork[0]["thread_id"]!=tid
        assert len(api.requests)==1
        run("resume",tid,"continue")
        run("resume",tid,"--reasoning-summary","none","--web-search","disabled","new defaults")
        run("resume",tid,"again")
        run("--service-tier","flex","--web-search","disabled","--approvals-reviewer","auto-review","task",input="  ")
        run("-s","danger-full-access","--web-search","cached","search")
        run("--no-read-memories","--read-memories","--subagents","--no-subagents","-",input="\ufeffhello\n")
        run("read",input="trailing spaces  ")
        return [sample(r) for r in api.requests]


class ReleaseCli(unittest.TestCase):
    def test_bundled_catalog_and_completions(self):
        import re
        with Api(None) as api:
            self.assertEqual(json.loads(api.run(BIN,"debug","models","--bundled").stdout),
                             json.loads(api.run(REFERENCE,"debug","models","--bundled").stdout))
            for shell in ("bash","elvish","fish","powershell","zsh"):
                expected=api.run(REFERENCE,"completion",shell).stdout
                expected=re.sub(r"codex(?!/)", "cordiact",expected).replace("CODEX_HOME","CORDIACT_HOME")
                output=api.run(BIN,"completion",shell).stdout
                self.assertEqual(output,expected)
                if shell=="bash":
                    self.assertEqual(output,api.run(BIN,"completion").stdout)
                    subprocess.run(["/bin/bash","-n"],text=True,input=output,check=True)
            self.assertFalse(api.requests)

    def test_debug_server_real_v2_trace(self):
        def trace(binary):
            with Api(reply) as api:
                p=api.run(binary,"debug","app-server","send-message-v2","fixture 消息")
                self.assertEqual(len(api.requests),1)
                self.assertEqual(api.requests[0]["input"][-1]["content"][0]["text"],"fixture 消息")
                self.assertIn("turn/completed notification: Completed",p.stdout)
                frames=[]
                for line in p.stdout.splitlines():
                    if line in ["> {","< {"]:
                        direction=line[0]
                        body=["{"]
                    elif line in ["> }","< }"]:
                        frames.append((direction,json.loads("\n".join(body+["}"]))))
                    elif line.startswith((">   ","<   ")):
                        body.append(line[2:])
                requests=[v for d,v in frames if d==">"]
                self.assertEqual([r["method"] for r in requests],["initialize","initialized","thread/start","turn/start"])
                del requests[0]["params"]["clientInfo"]
                for r in requests:
                    r.pop("id",None)
                    r.get("params",{}).pop("threadId",None)
                observed=[v.get("method") for d,v in frames if d=="<" and
                          v.get("method","").startswith(("thread/started","turn/","item/"))]
                self.assertNotIn("item/agentMessage/delta",observed)
                return requests,observed
        self.assertEqual(trace(BIN),trace(REFERENCE))

    def test_prompts_and_saved_defaults(self):
        self.assertEqual(cases(REFERENCE),cases(BIN))

    def test_all_command_help(self):
        catalog=json.loads((ROOT/"upstream/codex/cli.json").read_text())["commands"]
        with Api(None) as api:
            for key,definition in catalog.items():
                with self.subTest(path=key):
                    raw=api.run(BIN,*key.split(),"--help").stdout
                    self.assertIn("Usage: cordiact",raw)
                    for name,letter in definition["options"].items():
                        self.assertIn("--"+name,raw)
                        if letter:self.assertIn("-"+letter+", --"+name,raw)
            self.assertEqual(api.run(BIN,"help","exec","review").stdout,api.run(BIN,"e","review","--help").stdout)
            self.assertNotEqual(api.run(BIN,"exec","-h").stdout,api.run(BIN,"exec","--help").stdout)
            self.assertFalse(api.requests)

    def test_invalid_combinations_have_no_model_side_effects(self):
        items=["exec --verbosity bad","exec --reasoning-summary bad","exec --web-search bad",
               "exec --service-tier fast resume id","exec --no-subagents resume id",
               "exec --no-read-memories fork id","exec --trust --ignore-user-config",
               "exec --worktree --ephemeral","exec --model a --model b",
               "exec review --title foo","exec review --uncommitted body",
               "exec --approvals-reviewer user --approve-for-me hi","exec -p ../foo task",
               "exec --enable unknown task","queue --message foo","exec --remote-auth-token-env KEY hi",
               "exec --no-such-option hello","mcp what","plugin marketplace what","debug nope",
               "exec fork --last task","exec --web-search disabled review --uncommitted","exec --verbosity high fork nonexistent"]
        with Api(None) as api:
            original=(api.codex/"config.toml").read_bytes()
            for line in items:
                with self.subTest(line=line):
                    ref=api.run(REFERENCE,*line.split(),check=False)
                    port=api.run(BIN,*line.split(),check=False)
                    self.assertTrue(ref.returncode)
                    self.assertEqual(port.returncode,ref.returncode,port.stderr)
            self.assertEqual(original,(api.codex/"config.toml").read_bytes())
            self.assertFalse(api.requests)

    def test_stdin_boms(self):
        def probe(binary):
            result=[]
            with Api(reply) as api:
                for data in [b"\xff\xfe"+"hello 🔬\n".encode("utf-16-le"),b"\xfe\xff"+"中国".encode("utf-16-be"),
                             b"\xff\xfe\0\0",b"\xbf",b"\xfe\xffa",b" \n"]:
                    p=subprocess.run([binary,"--disable","plugins","exec","--json","-"],input=data,
                        cwd=api.ws,env=api.env,capture_output=True,timeout=15)
                    result.append(p.returncode)
                return result,[sample(r) for r in api.requests]
        self.assertEqual(probe(BIN),probe(REFERENCE))

    def test_exact_protocol_files(self):
        with Api(None) as api:
            for kind in ("ts","json-schema"):
                for flags in [[],["--experimental"]]:
                    def snapshot(binary):
                        dest=api.tmp/(binary.name+"-"+kind+str(len(flags)))
                        api.run(binary,"app-server","generate-"+kind,"--out",str(dest),*flags)
                        return {p.relative_to(dest):p.read_bytes() for p in dest.rglob("*") if p.is_file()}
                    ref=snapshot(REFERENCE)
                    other=snapshot(BIN)
                    self.assertEqual(set(ref),set(other))
                    for p,raw in ref.items():
                        self.assertEqual(raw,other[p],str(p))
            self.assertFalse(api.requests)

    def test_profile_strict_mode_and_ignored_rules(self):
        with Api(reply) as api:
            (api.codex/"work.config.toml").write_text('model_reasoning_effort="high"\nmodel_verbosity="medium"\n')
            for binary in [REFERENCE,BIN]:
                api.run(binary,"exec","-p","work","--strict-config","--verbosity","high","hello")
            self.assertEqual(sample(api.requests[0]),sample(api.requests[1]))
            (api.codex/"rules").mkdir(exist_ok=True)
            (api.codex/"rules/bad.rules").write_text("broken(")
            self.assertNotEqual(api.run(BIN,"exec","bad",check=False).returncode,0)
            api.run(BIN,"exec","--ignore-rules","ok")
            path=api.codex/"config.toml"
            path.write_text("unrecognized_setting=true\n"+path.read_text())
            p=api.run(BIN,"exec","--strict-config","--ignore-rules","bad",check=False)
            self.assertNotEqual(p.returncode,0)
            self.assertIn("unrecognized_setting",p.stderr)
            path.write_text("invalid = [[")
            api.run(BIN,"exec","--ignore-user-config","--ignore-rules","-c","model_provider=fixture",
                "-c",f"model_providers.fixture.base_url={api.url}","ok")
            self.assertEqual(len(api.requests),4)

    def test_saved_trust(self):
        with Api(reply) as api:
            path=api.codex/"config.toml"
            base=path.read_text().split("[projects.")[0]
            path.write_text(base)
            api.run(BIN,"exec","--trust","--ephemeral","trusted")
            self.assertRegex(path.read_text(),r'trust_level\s*=\s*"trusted"')
            path.write_text(path.read_text().replace('"trusted"','"untrusted"'))
            before=path.read_bytes()
            p=api.run(BIN,"exec","--trust","blocked",check=False)
            self.assertNotEqual(p.returncode,0)
            self.assertEqual(path.read_bytes(),before)
            self.assertEqual(len(api.requests),1)

if __name__=="__main__":
    unittest.main(verbosity=2)
