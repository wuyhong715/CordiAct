"""PID-backed daemon lifecycle, local queue discovery and managed restart recovery."""
from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import time
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from remote import listener
from responses import Api
from submissions import reply, saved


def invoke(api,binary,*args,ok=True):
    p=api.run(binary,"app-server","daemon",*args,check=ok,timeout=45)
    if not ok:
        assert p.returncode, args
        return p.stderr
    return json.loads(p.stdout)


def observation(binary):
    with Api(None) as api:
        path=api.codex/"app-server-control/app-server-control.sock"
        cold=invoke(api,binary,"stop")
        invoke(api,binary,"version",ok=False)
        with listener(api,binary,"unix://"+str(path)):
            hot=invoke(api,binary,"version")
            invoke(api,binary,"stop",ok=False)
            assert invoke(api,binary,"version")==hot
        for row in (cold,hot):
            assert row.pop("socketPath")==str(path)
            selected=Path(row.pop("managedCodexPath"))
            assert selected.parent==api.codex/"packages/app-server-daemon/current/bin"
            version=row.pop("cliVersion")
            assert row.pop("appServerVersion",version)==version
        return cold,hot


def wait_for(api,path,tid,count):
    with Editor(api,socket=path) as e:
        e.initialize(experimental=True)
        limit=time.monotonic()+16
        while time.monotonic()<limit:
            state=e.call("thread/read",threadId=tid,includeTurns=True)["thread"]
            if state["status"]["type"]=="idle" and len(state["turns"])==count:
                return state
            time.sleep(.08)
        raise AssertionError((state["status"],len(state["turns"]),count))


class Lifecycle(unittest.TestCase):
    def test_version_and_unmanaged_socket(self):
        self.assertEqual(observation(BIN),observation(REFERENCE))

    def test_launch_discovery_recovery_and_pinning(self):
        with Api(reply) as api:
            tid=saved(api)
            def run(*args,ok=True):
                return invoke(api,BIN,*args,ok=ok)
            try:
                with ThreadPoolExecutor(max_workers=2) as workers:
                    launched=list(workers.map(lambda _:run("start"),range(2)))
                self.assertCountEqual([p["status"] for p in launched],["started","alreadyRunning"])
                first=next(p for p in launched if p["status"]=="started")
                self.assertEqual(first["backend"],"pid")
                path=Path(first["socketPath"])
                self.assertTrue(path.is_socket())
                self.assertTrue(Path(first["managedCodexPath"]).is_file())
                self.assertEqual(run("version")["appServerVersion"],first["cliVersion"])
                self.assertEqual(run("bootstrap")["status"],"bootstrapped")
                self.assertEqual(run("disable-remote-control")["status"],"alreadyDisabled")
                self.assertNotEqual(api.run(BIN,"queue","--thread",tid,"--message","bad",
                                            "--no-daemon",check=False).returncode,0)
                queued=api.run(BIN,"queue","--thread",tid,"--message","durable","--resume")
                self.assertIn(tid,queued.stdout)
                self.assertIn("durable",json.dumps(wait_for(api,path,tid,2)))
                self.assertEqual(len(api.requests),2)
                restart=run("restart")
                self.assertNotEqual(restart["pid"],first["pid"])
                self.assertEqual(restart["status"],"restarted")
                with Editor(api,socket=path) as e:
                    e.initialize(experimental=True)
                    self.assertIn(tid,e.call("thread/loaded/list")["data"])
                self.assertEqual(len(api.requests),2)
                # Loaded sessions dispatch after queue/add, even without --resume.
                api.run(BIN,"queue","--thread",tid,"--message","next")
                self.assertIn("next",json.dumps(wait_for(api,path,tid,3)))
                self.assertEqual(len(api.requests),3)
                self.assertEqual(run("stop")["status"],"stopped")
                self.assertFalse(path.is_symlink())
                self.assertEqual(run("stop")["status"],"notRunning")
                selected=Path(first["managedCodexPath"]).resolve().parent.parent
                (selected/"lib/cordiact/cli.mjs").write_text("throw Error('changed')")
                self.assertIn("verification",run("start",ok=False))
                result=run("update","--from-cli","--yes")
                self.assertEqual(result["status"],"updated")
                self.assertEqual(run("start")["status"],"started")
                self.assertEqual(len(api.requests),3)
            finally:
                run("stop")

    def test_state_never_signals_an_unrelated_pid(self):
        with Api(None) as api:
            import os
            state=api.codex/"app-server-daemon"
            state.mkdir(mode=0o700)
            p=os.getpid()
            (state/"daemon.pid").write_text(str(p))
            (state/"instance.json").write_text(json.dumps(dict(pid=p,start="stale",
                node="/not/a/runtime",module="/not/a/cli.mjs")))
            self.assertEqual(invoke(api,BIN,"stop")["status"],"notRunning")
            self.assertEqual(p,os.getpid())


if __name__=="__main__":
    unittest.main(verbosity=2)
