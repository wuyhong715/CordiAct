"""Exercise editor-supplied tools with the 0.180.0 stdio protocol and model fixture."""
import json
import unittest

from app_server import Editor, content
from parity import BIN, REFERENCE, code
from permissions import reply, sequence
from responses import Api, function, message, sse


def spec(name, **kw):
    return dict(type="function", name=name, description="Lookup project items",
                inputSchema=dict(type="object", properties={"id":{"type":"string"}},
                                 required=["id"],additionalProperties=False),**kw)


def namespace(name, tools):
    return dict(type="namespace",name=name,description="Project data",tools=tools)


def lookup(call_id, group=False):
    item=function("read" if group else "check_one",call_id,id="number")
    if group:
        item["namespace"]="items"
    return item


def text(value, success=True):
    return dict(success=success,contentItems=[dict(type="inputText",text=value)])


def send(e, result):
    frame=e.wait("item/tool/call")
    data=frame["params"].copy()
    data.pop("threadId")
    data.pop("turnId")
    e.send(dict(id=frame["id"], result=result))
    return data


def visible(frames):
    result=[]
    for frame in frames:
        if frame.get("method") not in ("item/started","item/completed"):
            continue
        item=frame["params"]["item"]
        if item["type"]=="dynamicToolCall":
            result.append({k:v for k,v in item.items() if k not in ("startedAtMs","completedAtMs","durationMs")})
    return result


def scenario(binary):
    answers=[
        text("success!"),dict(success=True,structuredContent={"a":"ok"}),
        dict(success=False,errorMessage="bad tool"),
        dict(success=False,contentItems=[dict(type="inputText",text="a"),dict(type="inputText",text="b")]),
        dict(success=True,contentItems=[dict(type="inputImage",imageUrl="https://example.org/image")]),
        dict(success=True,contentItems=[dict(type="inputAudio",audioUrl="https://example.org/audio")]),
        dict(success="invalid")]
    calls=[lookup("call"+str(n),n==1) for n in range(len(answers))]
    tools=[spec("check_one"),namespace("items",[spec("read"),spec("find_ticket",deferLoading=True)])]
    with Api(sequence(*calls,message("done"))) as api,Editor(api,binary) as e:
        e.initialize(experimental=True)
        tid=e.start(dynamicTools=tools)
        e.turn(tid,"check")
        params=[send(e,answer) for answer in answers]
        e.complete()
        seen=[s for s in api.requests[0]["tools"] if s.get("name") in ("check_one","items")]
        assert len(seen)==2 and "find_ticket" not in str(seen)
        results=[reply(api,c["call_id"])["output"] for c in calls]
        events=visible(e.frames)
        assert len(events)==len(calls)*2
        return params,results,seen,events


def isolate(e):
    return dict(model="gpt-5.5",cwd=str(e.api.ws),ephemeral=True,
                isolatedDynamicTools=True,environments=[],dynamicTools=[spec("check_one")],
                baseInstructions="TASKINFO",developerInstructions="RULES")


def isolated(binary):
    with Api(sequence(lookup("clean"),message("answer"))) as api:
        (api.ws/"AGENTS.md").write_text("AMBIENT WORKSPACE")
        (api.codex/"AGENTS.md").write_text("AMBIENT HOME")
        with Editor(api,binary) as e:
            e.initialize(experimental=True)
            opened=e.call("thread/start",**isolate(e))
            assert opened["isolatedDynamicTools"] and opened["runtimeWorkspaceRoots"]==[]
            tid=opened["thread"]["id"]
            e.turn(tid,"hello")
            send(e,text("ok"))
            e.complete()
            first=api.requests[0]
            assert len(first["tools"])==1
            assert "AMBIENT" not in json.dumps(api.requests)
            messages=[(i["role"],[c["text"] for c in i["content"]]) for i in first["input"]]
            return messages,first["tools"],reply(api,"clean")["output"]


class Dynamic(unittest.TestCase):
    def test_calls_events_receipts_and_unsafe_media_match_release(self):
        self.assertEqual(scenario(BIN),scenario(REFERENCE))

    def test_isolation_matches_explicit_instructions_and_exact_catalog(self):
        self.assertEqual(isolated(BIN),isolated(REFERENCE))

    def test_isolation_rejects_ambient_actions_and_skips_extensions(self):
        tasks=[function("exec_command","denied",cmd="printf no > denied"),message("done")]
        with Api(sequence(*tasks)) as api:
            with (api.codex/"config.toml").open("a") as f:
                f.write('\n[features]\nmemories=true\n[mcp_servers.disabled_fixture]\n'
                        'command="missing-server"\nrequired=true\n')
            with Editor(api,opts=("--plugin",str(api.ws/"missing-plugin.ts"))) as e:
                e.initialize(experimental=True)
                args=isolate(e)
                for k,v in (("ephemeral",False),("baseInstructions",None),("developerInstructions",None),
                            ("runtimeWorkspaceRoots",[str(api.ws)]),("environments",None)):
                    e.call("thread/start",expected_error=-32600,**{**args,k:v})
                started=e.call("thread/start",**args)
                tid=started["thread"]["id"]
                e.call("review/start",threadId=tid,target=dict(type="uncommittedChanges"),expected_error=-32600)
                e.call("turn/start",threadId=tid,input=content("bad"),environments=[{"environmentId":"local"}],
                       expected_error=-32600)
                e.call("turn/start",threadId=tid,input=[dict(type="localImage",path=str(api.ws/"file"))],
                       expected_error=-32600)
                e.turn(tid,"try")
                e.complete()
                self.assertIn("unsupported",reply(api,"denied")["output"])
                self.assertFalse((api.ws/"denied").exists())
            self.assertFalse(list(api.codex.rglob("rollout-*.jsonl")))
            self.assertFalse((api.codex/"memories_v2").exists())

    def test_visibility_duplicates_and_legacy_format(self):
        with Api(sequence(lookup("legacy",True),message("done"))) as api:
            with Editor(api) as e:
                e.initialize()
                e.call("thread/start",dynamicTools=[spec("first")],expected_error=-32600)
            with Editor(api) as e:
                e.initialize(experimental=True)
                old=spec("read",namespace="items")
                del old["type"]
                for bad in [
                    [spec("foo",deferLoading=True)], [spec("a"),spec("a")],
                    [spec("a"),old], [spec("mcp__other")], [spec("a b")],
                    [namespace("n",[])], [namespace("web",[spec("a")])],
                    [namespace("n",[spec("a"),spec("a")])],
                    [namespace("n",[spec("a")]),namespace("n",[spec("b")])],
                ]:
                    e.call("thread/start",dynamicTools=bad,expected_error=-32600)
                tid=e.start(dynamicTools=[old])
                e.turn(tid)
                call=send(e,text("legacy"))
                e.complete()
                self.assertEqual(call["namespace"],"items")
                self.assertEqual(reply(api,"legacy")["output"],"legacy")

    def test_search_and_resume(self):
        search=dict(type="tool_search_call",execution="client",arguments={"query":"find_ticket"},
                    id="ts_1",call_id="discover",status="completed")
        with Api(sequence(search,message("first"),lookup("restored"),message("second",item="next"))) as api:
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.start(dynamicTools=[spec("check_one"),namespace("items",[spec("find_ticket",deferLoading=True)])])
                e.turn(tid)
                e.complete()
                ns=next(t for t in reply(api,"discover")["tools"] if t["name"]=="items")
                self.assertEqual(ns["description"],"Project data")
                self.assertTrue(ns["tools"][0]["defer_loading"])
            with Editor(api) as e:
                e.initialize(experimental=True)
                e.call("thread/resume",threadId=tid)
                e.turn(tid)
                send(e,dict(success=True,structuredContent={"ok":True}))
                e.complete()
                self.assertEqual(reply(api,"restored")["output"],'{"ok":true}')
                data=e.call("thread/read",threadId=tid,includeTurns=True)
                self.assertIn("dynamicToolCall",str(data))

    def test_interrupt_abandons_pending_client_request(self):
        with Api(sequence(lookup("pending"),message("recovered"))) as api,Editor(api) as e:
            e.initialize(experimental=True)
            tid=e.start(dynamicTools=[spec("check_one")])
            turn=e.turn(tid,"first")
            frame=e.wait("item/tool/call")
            e.call("turn/interrupt",threadId=tid,turnId=turn)
            e.complete(expected="interrupted")
            e.send(dict(id=frame["id"],result=text("late reply")))
            e.turn(tid,"next")
            e.complete()
            self.assertNotIn("late reply",json.dumps(api.requests))
            self.assertIn("interrupt",reply(api,"pending")["output"].lower())

    def test_code_mode_structured_result_and_failure(self):
        script='text(await tools.check_one({id:"X"}));text(await tools.check_one({id:"Y"}));'
        with Api(sequence(code(script,"cell"),message("done"))) as api,Editor(api) as e:
            e.initialize(experimental=True)
            tid=e.start(dynamicTools=[spec("check_one")],model="gpt-6.3-astra")
            e.turn(tid)
            send(e,dict(success=True,structuredContent={"a":"ok"}))
            send(e,dict(success=False,errorMessage="broken"))
            e.complete()
            values=[json.loads(p["text"]) for p in reply(api,"cell")["output"] if p["text"].startswith("{")]
            self.assertEqual(values[0]["structuredContent"],{"a":"ok"})
            self.assertFalse(values[0]["isError"])
            self.assertEqual(values[1],{"content":[{"type":"text","text":"broken"}],"isError":True})


if __name__=="__main__":
    unittest.main(verbosity=2)
