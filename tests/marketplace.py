"""Local and Git plugin lifecycle versus the pinned release, with no registry account."""
import json
import os
from pathlib import Path
import subprocess
import sys
import unittest

from app_server import Editor
from mcp import SERVER
from parity import BIN, REFERENCE
from responses import Api
from tui import reply

OPTIONS = ("-c", "features.plugins=true", "-c", "features.remote_plugin=false")
URL = "https://example.invalid/release-plugins.git"


def put(path, value):
    path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text(value if isinstance(value,str) else json.dumps(value))


def sample(api, mcp=False):
    api.env.update(GIT_ALLOW_PROTOCOL="file", GIT_TERMINAL_PROMPT="0")
    root=api.tmp/"local market"
    plugin=root/"plugins/sample"
    market=root/".agents/plugins/marketplace.json"
    put(market, dict(name="debug",plugins=[dict(name="sample",source=dict(source="local",path="./plugins/sample"))]))
    put(plugin/".codex-plugin/plugin.json",dict(name="sample",version="1.2.3",description="Sample plugin",
        skills="./skills/", interface=dict(displayName="Example",shortDescription="One",category="Example",
          capabilities=["code","read"],defaultPrompt="Try X"),keywords=["a","b"]))
    put(plugin/"skills/demo/SKILL.md","---\nname: demo\ndescription: Example skill\n---\nPlugin skill fixture\n")
    if mcp:
        put(plugin/".mcp.json",{"mcpServers":{"fixture":{"type":"stdio","command":sys.executable,
                "args":[str(SERVER)],"env":{"LOG":str(api.tmp/"log")}}}})
    return root,plugin,market


def run(api,binary,*args,check=True):
    p=subprocess.run([binary,*OPTIONS,*args],env=api.env,cwd=api.ws,timeout=30,input="",
                     text=True,capture_output=True)
    if check and p.returncode:
        raise AssertionError((args,p.returncode,p.stderr[-750:]))
    return p


def git(api,root,*args):
    subprocess.run(["git","-c","user.name=Codex Test","-c","user.email=codex@example.invalid",
                    "-c","commit.gpgsign=false",*args],cwd=root,env=api.env,check=True,capture_output=True)


def normalized(api,value):
    return json.loads(json.dumps(value,ensure_ascii=False).replace(str(api.tmp),"$TMP"))


def lifecycle(binary,remote=False):
    with Api(None) as api:
        root,plugin,market=sample(api)
        source=str(root)
        if remote:
            git(api,root,"init","--quiet","-b","main")
            git(api,root,"add",".")
            git(api,root,"commit","-m","initial")
            api.env.update(GIT_CONFIG_COUNT="1",GIT_CONFIG_KEY_0=f"url.{root}.insteadOf",GIT_CONFIG_VALUE_0=URL)
            source=URL
        rows=[]
        def call(*args,ok=True):
            r=run(api,binary,"plugin",*args,check=ok)
            if not ok:
                assert r.returncode, args
                rows.append(r.returncode)
                return
            rows.append(json.loads(r.stdout) if "--json" in args else r.stdout)
        call("marketplace","list","--json")
        call("list")
        call("list","--json")
        call("list","--available",ok=False)
        if remote:
            call("marketplace","add",source,"--ref","missing-ref",ok=False)
            assert not (api.codex/".tmp/marketplaces/debug").exists()
            call("marketplace","add",source,"--sparse","plugins/sample",ok=False)
        call("marketplace","add",source,"--json")
        call("marketplace","add",source)
        call("marketplace","list")
        call("marketplace","list","--json")
        call("list","--json")
        call("list","--marketplace","debug","--json","--available")
        call("list")
        call("list","-m","missing","--json")
        call("add","sample",ok=False)
        call("add","sample@debug","-m","another",ok=False)
        call("marketplace","upgrade","--json")
        call("marketplace","upgrade","debug","--json",ok=remote)
        if remote:
            put(plugin/"new.txt","updated")
            git(api,root,"add",".")
            git(api,root,"commit","-m","update")
            call("marketplace","upgrade","debug","--json")
            assert (api.codex/".tmp/marketplaces/debug/plugins/sample/new.txt").read_text()=="updated"
            put(market,dict(name="changed",plugins=[]))
            git(api,root,"commit","-am","inconsistent")
            call("marketplace","upgrade","debug","--json",ok=False)
        call("add","sample@debug","--json")
        call("add","sample","-m","debug")
        installed=api.codex/"plugins/cache/debug/sample/1.2.3"
        assert (installed/"skills/demo/SKILL.md").is_file()
        call("list","--available","--json")
        call("list")
        call("remove","sample","--marketplace","debug","--json")
        assert not installed.exists()
        call("remove","sample@debug")
        call("add","sample@debug","--json")
        call("marketplace","remove","debug","--json")
        assert root.is_dir() and installed.exists()
        call("list","--json")
        call("remove","sample@debug","--json")
        call("marketplace","remove","debug",ok=False)
        assert not api.requests
        return normalized(api,rows)


def editor_sample(binary):
    with Api(None) as api:
        root,plugin,market=sample(api,True)
        put(plugin/"hooks/hooks.json",{"hooks":{"UserPromptSubmit":[{"hooks":[{"type":"command","command":"true"}]}]}})
        results=[]
        with Editor(api,binary,opts=OPTIONS) as e:
            e.initialize(experimental=True)
            target=dict(marketplacePath=str(market),pluginName="sample")
            for method,params in [
                ("marketplace/add",dict(source=str(root))),("plugin/list",{}),
                ("plugin/read",target),("plugin/installed",{}),("plugin/install",target),
                ("plugin/installed",{}),("skills/list",{}),("plugin/read",target),
                ("plugin/reconcile",{}),("plugin/uninstall",dict(pluginId="sample@debug")),
                ("marketplace/remove",dict(marketplaceName="debug"))]:
                item=e.call(method,**params)
                if method=="skills/list":
                    item=[s for s in item["data"][0]["skills"] if s.get("pluginId")]
                    assert [s["name"] for s in item]==["sample:demo"]
                results.append(item)
        return normalized(api,results)


class Marketplace(unittest.TestCase):
    def test_local(self):
        self.assertEqual(lifecycle(BIN),lifecycle(REFERENCE))

    def test_git_update_and_rollback(self):
        self.assertEqual(lifecycle(BIN,True),lifecycle(REFERENCE,True))

    def test_editor_lifecycle(self):
        self.assertEqual(editor_sample(BIN),editor_sample(REFERENCE))

    def test_invalid_source_and_pinned_cache(self):
        with Api(None) as api:
            root,plugin,market=sample(api)
            run(api,BIN,"plugin","marketplace","add",str(root))
            run(api,BIN,"plugin","add","sample@debug")
            installed=api.codex/"plugins/cache/debug/sample/1.2.3/skills/demo/SKILL.md"
            before=installed.read_bytes()
            (plugin/"link").symlink_to(api.codex/"config.toml")
            self.assertNotEqual(run(api,BIN,"plugin","add","sample@debug",check=False).returncode,0)
            self.assertEqual(installed.read_bytes(),before)
            (plugin/"link").unlink()
            put(market,dict(name="debug",plugins=[dict(name="sample",source="../outside")]))
            self.assertNotEqual(run(api,BIN,"plugin","add","sample@debug",check=False).returncode,0)
            self.assertEqual(installed.read_bytes(),before)
            self.assertNotEqual(run(api,BIN,"plugin","remove","../sample@debug",check=False).returncode,0)
            self.assertEqual(installed.read_bytes(),before)

    def test_installed_mcp_and_namespaced_skill(self):
        with Api(reply) as api:
            root,_,_=sample(api,True)
            run(api,BIN,"plugin","marketplace","add",str(root))
            run(api,BIN,"plugin","add","sample@debug")
            self.assertEqual([s["name"] for s in json.loads(run(api,BIN,"mcp","list","--json").stdout)],["fixture"])
            with Editor(api,BIN,opts=OPTIONS) as e:
                e.initialize(experimental=True)
                tid=e.start()
                e.turn(tid,"$sample:demo")
                e.complete()
                self.assertIn("Plugin skill fixture",json.dumps(api.requests[-1]))
                self.assertIn("tools/list",(api.tmp/"log").read_text())
                e.call("thread/settings/update",threadId=tid,disabledPluginIds=["sample@debug"])
                self.assertFalse(e.call("mcpServerStatus/list",threadId=tid)["data"])
                other=e.start(disabledPluginIds=["sample@debug"])
                e.turn(other,"$sample:demo")
                e.complete()
                self.assertNotIn("Plugin skill fixture",json.dumps(api.requests[-1]))
            run(api,BIN,"plugin","remove","sample@debug")
            self.assertEqual(json.loads(run(api,BIN,"mcp","list","--json").stdout),[])


if __name__=="__main__":
    unittest.main(verbosity=2)
