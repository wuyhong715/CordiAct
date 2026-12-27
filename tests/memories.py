"""Isolated Codex memories fixtures. No real model endpoint or user history."""
from datetime import datetime, timezone
import json
import os
import threading
from concurrent.futures import ThreadPoolExecutor
import time
import unittest

from app_server import Editor
from parity import BIN, REFERENCE, code
from responses import Api, function, message, sse

ON = ('--enable', 'memories')
DEDICATED = (*ON, '-c', 'memories.dedicated_tools=true')
SUMMARY = """v1
## User Profile
Maintainer of this repository.
## User preferences
Use concise Chinese comments.
## General Tips
Run the small test first.
## What's in Memory
"""
SUMMARY1 = '## User Profile\nPorted the CLI.\n'
KEY = 'sk-' + 'F' * 36


def phase(req):
    return req.get("client_metadata", {}).get("x-openai-subagent", "main")


def by_phase(api, name):
    return [req for req in api.requests if phase(req) == name]


def seed(api, prompt="fixture: migrate the terminal", opts=ON, **kw):
    with Editor(api, opts=opts) as editor:
        editor.initialize()
        tid = editor.start(**kw)
        editor.turn(tid, prompt)
        editor.complete()
        return tid


def idle(api, hours=7):
    for path in api.codex.glob('sessions/**/rollout-*.jsonl'):
        then = time.time() - hours * 3600
        os.utime(path, (then, then))


def tick(api, *args, opts=ON):
    return api.run(BIN, 'exec', '--json', *opts, *args, '--no-subagents', 'another request')


def read_memory(api, version="memories_v2"):
    return next((api.codex / version).glob("*/memory_summary.md"))


def output(request, key):
    return next(x["output"] for x in request["input"] if x.get("call_id")==key and "output" in x)


def summarizer(req, n):
    mode = phase(req)
    if mode == 'memory_extraction':
        if "raw_memory" in req["text"]["format"]["schema"]["properties"]:
            return sse([message(json.dumps(dict(rollout_summary="legacy", rollout_slug=None, raw_memory="v1 evidence")))], n)
        return sse([message(json.dumps(dict(rollout_summary="remember 效率 " + KEY, rollout_slug="Refactor UI/../A")))], n)
    if mode == "memory_consolidation":
        before = sum(i["type"]=="function_call_output" for i in req["input"])
        if before == 0:
            return sse([{**function("read", "diff", path="phase2_workspace_diff.md"), "namespace":"memories"}], n)
        if before == 1:
            diff = json.loads(output(req, "diff"))["content"]
            summary = SUMMARY1 if 'raw_memories.md' in diff else SUMMARY
            return sse([function("write_memory","commit",path="memory_summary.md",content=summary)], n)
        return sse([message("updated")], n)
    return sse([message("OK")], n)


def tool_probe(binary):
    stamp = datetime.now(timezone.utc).strftime('%Y-%m-%dT%H-%M-%S')
    filename = stamp + "-language.md"
    path = "extensions/ad_hoc/notes/" + filename
    calls = [
        function("add_ad_hoc_note", "create", filename=filename, note="preferred Rust\nUse pnpm\n"),
        function("list", "list", path="extensions/ad_hoc/notes"),
        function("read", "read", path=path, line_offset=2, max_lines=1),
        function("search", "search", queries=["Rust","pnpm"], path="extensions/ad_hoc/notes",
                 match_mode={"type":"all_within_lines","line_count":2}),
    ]

    def model(req,n):
        # Official Codex may start a consolidation even on an empty root.
        if req["model"] != "gpt-5.5" or phase(req) != "main":
            return sse([message("OK")], n)
        count = sum(i.get("type")=="function_call_output" for i in req["input"])
        item = {**calls[count],"namespace":"memories"} if count<len(calls) else message("done")
        return sse([item], n)

    with Api(model) as api:
        api.run(binary, "exec", "--json", *DEDICATED, "--no-subagents", "Please remember that I use Rust")
        request = next(r for r in reversed(api.requests) if r["model"]=="gpt-5.5" and phase(r)=="main")
        tool = next(t for t in request["tools"] if t.get("name")=="memories")
        return tool, [json.loads(output(request,c["call_id"]).replace(stamp,"DATE")) for c in calls]


class Memories(unittest.TestCase):
    def test_official_tool_declarations_and_outputs(self):
        self.assertEqual(tool_probe(BIN), tool_probe(REFERENCE))

    def test_default_off_ephemeral_and_unconsented_history(self):
        with Api(summarizer) as api:
            seed(api, "private history", opts=())
            seed(api, "private session", opts=DEDICATED, ephemeral=True)
            self.assertFalse(list(api.codex.glob('memories*')))
            idle(api)
            tick(api)
            self.assertEqual(len(api.requests), 3)
            for req in api.requests:
                self.assertNotIn("memories", [t.get("name") for t in req["tools"]])
                self.assertNotIn("MEMORY_SUMMARY BEGINS", json.dumps(req))

    def test_consolidation_explicit_flex_tier(self):
        with Api(summarizer) as api:
            seed(api, "fixture: preferences")
            idle(api)
            tick(api, "-c", 'memories.consolidation_service_tier="flex"')
            records=by_phase(api,"memory_consolidation")
            self.assertTrue(records)
            self.assertTrue(all(record.get("service_tier")=="flex" for record in records))

    def test_model_pipeline_injection_redaction_and_idle(self):
        with Api(summarizer) as api:
            tid = seed(api, "fixture: migrate the terminal " + KEY)
            tick(api)
            self.assertEqual(len(api.requests), 2)
            idle(api)
            p = tick(api, '-c', 'memories.extract_model="summarize-1"', '-c', 'memories.consolidation_model="merge-2"')
            self.assertEqual(len(by_phase(api,"memory_extraction")), 1, (p.stderr, [phase(r) for r in api.requests]))
            req = by_phase(api,"memory_extraction")[0]
            self.assertEqual(req["model"],"summarize-1")
            self.assertEqual(req["tools"],[])
            self.assertIn("fixture: migrate",json.dumps(req["input"]))
            self.assertNotIn(KEY,json.dumps(req))
            self.assertEqual(req["text"]["format"]["schema"]["required"],["rollout_summary","rollout_slug"])
            records = by_phase(api,"memory_consolidation")
            self.assertEqual(len(records),3,p.stderr)
            self.assertEqual(records[-1]["model"],"merge-2")
            # ModelInfo::service_tier_for_request omits the default sentinel.
            self.assertNotIn("service_tier",records[-1])
            self.assertNotIn(KEY,json.dumps(records))
            self.assertNotIn("exec_command",json.dumps(records[-1]["tools"]))
            path = read_memory(api)
            self.assertEqual(path.read_text(),SUMMARY)
            self.assertEqual(path.stat().st_mode & 0o777,0o600)
            self.assertFalse((path.parent / "phase2_workspace_diff.md").exists())
            rollouts=list((path.parent / "rollout_summaries").glob("*.md"))
            self.assertEqual(len(rollouts),1)
            self.assertIn(tid,rollouts[0].read_text())
            self.assertIn("[REDACTED_SECRET]",rollouts[0].read_text())
            self.assertTrue(rollouts[0].name.endswith('-refactor_ui____a.md'),rollouts[0])
            tick(api)
            self.assertEqual(len(by_phase(api,"memory_extraction")),1)
            self.assertEqual(len(by_phase(api,"memory_consolidation")),3)
            self.assertIn("Use concise Chinese comments.", json.dumps(api.requests[-1]))
            tick(api,"-c","memories.use_memories=false")
            self.assertNotIn("Use concise Chinese comments.", json.dumps(api.requests[-1]))
            tick(api,"-c","memories.generate_memories=false")
            self.assertIn("Use concise Chinese comments.", json.dumps(api.requests[-1]))
            tick(api,opts=())
            self.assertNotIn("Use concise Chinese comments.", json.dumps(api.requests[-1]))
            self.assertNotIn("remember",p.stdout)

    def test_v1_dual_write_and_fallback_model(self):
        flags=(*ON,'-c','memories.version="v1"','-c','memories.dual_write=true')
        with Api(summarizer) as api:
            seed(api,opts=flags)
            idle(api)
            run=tick(api,opts=flags)
            self.assertEqual(len(by_phase(api,"memory_extraction")),2,run.stderr)
            self.assertEqual({r['model'] for r in api.requests},{"gpt-5.5"})
            path=read_memory(api,"memories")
            self.assertEqual(path.read_text(),SUMMARY1)
            self.assertIn("v1 evidence",(path.parent/"raw_memories.md").read_text())
            self.assertEqual(read_memory(api).read_text(),SUMMARY)
            tick(api,opts=flags)
            self.assertIn("Ported the CLI.",json.dumps(api.requests[-1]))
            tick(api,'-c','memories.version="v2"')
            self.assertIn("Use concise Chinese comments.",json.dumps(api.requests[-1]))

    def test_external_context_and_disabled_generation_are_ineligible(self):
        def external(req,n):
            if n==1:
                return sse([dict(type="web_search_call",id="ws_1",status="completed",
                                 action={"type":"search","query":"static test"}),message("ok")],n)
            return summarizer(req,n)
        with Api(external) as api:
            tid=seed(api,opts=(*ON,"-c","memories.disable_on_external_context=true"))
            log=next(api.codex.glob("sessions/**/*"+tid+".jsonl")).read_text()
            self.assertIn('"mode":"polluted"',log)
            seed(api,opts=(*ON,"-c","memories.generate_memories=false"))
            idle(api)
            tick(api)
            self.assertFalse(by_phase(api,"memory_extraction"))

    def test_invalid_responses_backoff_and_last_good_snapshot(self):
        def sometimes_invalid(req,n):
            if phase(req)=="memory_extraction" and "invalid example" in json.dumps(req):
                return sse([message('{"rollout_summary":"should not survive","rollout_slug":"bad","extra":true}')],n)
            if phase(req)=="memory_consolidation" and "broken merge" in json.dumps(req):
                return sse([message('untrusted reply')],n)
            if phase(req)=="memory_extraction" and "second request" in json.dumps(req):
                return sse([message('{"rollout_summary":"broken merge","rollout_slug":"bad"}')],n)
            return summarizer(req,n)
        with Api(sometimes_invalid) as api:
            seed(api)
            seed(api,"invalid example")
            idle(api)
            tick(api)
            self.assertEqual(len(by_phase(api,"memory_extraction")),2)
            path=read_memory(api)
            self.assertEqual(path.read_text(),SUMMARY)
            self.assertEqual(len(list(path.parent.glob("rollout_summaries/*.md"))),1)
            seed(api, "second request")
            for f in api.codex.glob("sessions/**/*.jsonl"):
                if "second request" in f.read_text():
                    then=time.time()-7*3600
                    os.utime(f,(then,then))
            tick(api)
            self.assertEqual(len(by_phase(api,"memory_extraction")),3)
            self.assertEqual(len(by_phase(api,"memory_consolidation")),4)
            self.assertEqual(path.read_text(),SUMMARY)
            tick(api)
            self.assertEqual(len(by_phase(api,"memory_consolidation")),4)
            self.assertNotIn("broken merge",json.dumps(api.requests[-1]))
            self.assertIn("Use concise Chinese comments.",json.dumps(api.requests[-1]))

    def test_concurrent_startup_claim(self):
        active=threading.Event()
        release=threading.Event()
        def paused(req,n):
            if phase(req)=="memory_extraction":
                active.set()
                release.wait(timeout=8)
            return summarizer(req,n)
        with Api(paused) as api, ThreadPoolExecutor(max_workers=2) as executor:
            seed(api)
            idle(api)
            first=executor.submit(tick,api)
            try:
                self.assertTrue(active.wait(timeout=10))
                tick(api)
            finally:
                release.set()
            first.result()
            self.assertEqual(len(by_phase(api,"memory_extraction")),1)
            self.assertEqual(len(by_phase(api,"memory_consolidation")),3)
            self.assertEqual(read_memory(api).read_text(),SUMMARY)

    def test_private_root_does_not_follow_directory_symlinks(self):
        with Api(summarizer) as api:
            outside=api.tmp/"not-a-store"
            outside.mkdir(mode=0o700)
            (api.codex/"memories_v2").symlink_to(outside)
            tick(api)
            self.assertEqual(list(outside.iterdir()),[])
            self.assertEqual(len(api.requests),1)

    def test_code_mode_uses_scoped_registry_and_prevents_private_reads(self):
        script = 'text(await tools.memories__list({}));'
        def model(req,n):
            if n==1:
                return sse([code(script,"cell")],n)
            if n==2:
                return sse([code('text(await tools.memories__read({path:"../config.toml"}))',"escape")],n)
            return sse([message('OK')],n)
        with Api(model) as api:
            tick(api, "-m", "gpt-6.3-astra",opts=DEDICATED)
            self.assertIn("entries",json.dumps(output(api.requests[-1],"cell")))
            denied=json.dumps(output(api.requests[-1],"escape"))
            self.assertIn("memories root",denied)
            self.assertNotIn(api.url,denied)

    def test_isolate_projects_and_limit_startup_work(self):
        with Api(summarizer) as api:
            seed(api,"seed 1")
            seed(api,"seed 2")
            idle(api)
            tick(api,"-c","memories.max_rollouts_per_startup=1")
            self.assertEqual(len(by_phase(api,"memory_extraction")),1)
            sibling=api.tmp/"sibling"
            sibling.mkdir()
            previous=api.ws
            api.ws=sibling
            tick(api,"--skip-git-repo-check")
            self.assertNotIn("Use concise Chinese comments.",json.dumps(api.requests[-1]))
            self.assertEqual(len(by_phase(api,"memory_extraction")),1)
            api.ws=previous
            tick(api)
            self.assertEqual(len(by_phase(api,"memory_extraction")),2)
            self.assertEqual(len(list(read_memory(api).parent.glob("rollout_summaries/*.md"))),2)

if __name__ == "__main__":
    unittest.main(verbosity=2)
