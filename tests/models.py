"""Pinned catalog, fallback metadata, mode presets and prompt rendering."""
import json
import unittest
from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api, message, sse


def fixture(_r,n):
    return sse([message("ok",item=f"reply{n}")],n)


def catalog(binary):
    with Api(fixture) as api,Editor(api,binary) as e:
        e.initialize(experimental=True)
        return [e.call("model/list",includeHidden=hidden) for hidden in (False,True)] + [
            e.call("model/list",limit=2),e.call("collaborationMode/list")]


def context(request):
    return [c["text"] for item in request["input"] if item.get("role")=="developer"
            for c in item.get("content",[]) if c.get("type")=="input_text"]


def sample(binary,model,checklist=False):
    with Api(fixture) as api:
        if checklist:
            with (api.codex/"config.toml").open("a") as f: f.write("[tools.update_plan]\nenabled=true\n")
        api.run(binary,"exec","--no-subagents","-m",model,"hello")
        request=api.requests[0]
        return {k:request.get(k) for k in ["model","parallel_tool_calls","reasoning","text","tools"]}, context(request)[0]


def modes(binary,model):
    with Api(fixture) as api,Editor(api,binary) as e:
        e.initialize(experimental=True)
        tid=e.start(model=model)
        result=[]
        for mode,instructions in [("plan",None),("default",None),("plan","## Plan tool\nUSER-TEXT")]:
            e.turn(tid,collaborationMode=dict(mode=mode,settings=dict(
                model=model,reasoning_effort=None,developer_instructions=instructions)))
            e.complete()
            request=api.requests[-1]
            active=[v for v in context(request) if v.startswith("<collaboration_mode>")][-1]
            if instructions:
                assert instructions in active
            else:
                assert "## Plan Mode vs update_plan tool" not in active
            result.append([active,request["reasoning"],context(request)[0]])
        return result


def custom_rows(api):
    bundled=json.loads(api.run(REFERENCE,"debug","models","--bundled").stdout)["models"]
    source=next(row for row in bundled if row["slug"]=="gpt-5.5")
    def row(name,priority,visibility="list",supported=True):
        prompt="You are custom-123."
        return {**source,"slug":name,"display_name":"Custom "+name,"priority":priority,
                "description":"custom fixture","visibility":visibility,"supported_in_api":supported,
                "context_window":385011,"default_reasoning_level":"low","base_instructions":prompt,
                "model_messages":{**source["model_messages"],"instructions_template":prompt}}
    return [row("second",8),row("private",4,"hide"),row("other",5,"list",False),row("first",7)]


def configure_catalog(api,rows):
    (api.codex/"models.json").write_text(json.dumps({"models":rows}))
    config=api.codex/"config.toml"
    config.write_text('model_catalog_json = "models.json"\n'+config.read_text().replace('model = "gpt-5.5"',''))


def custom_session(api,binary):
    with Editor(api,binary) as e:
        e.initialize(experimental=True)
        lists=[e.call("model/list",includeHidden=hidden) for hidden in (False,True)]
        thread=e.call("thread/start",cwd=str(api.ws),approvalPolicy="never")
        e.turn(thread["thread"]["id"])
        e.complete()
        req=api.requests[-1]
        return (lists,thread["model"],req["model"],req["reasoning"],
                req["parallel_tool_calls"],context(req)[0])


class Models(unittest.TestCase):
    maxDiff=1800

    def test_catalog_and_modes_match_official_order_and_fields(self):
        self.assertEqual(catalog(BIN),catalog(REFERENCE))

    def test_custom_catalog_order_filter_default_and_request(self):
        with Api(fixture) as api:
            rows=custom_rows(api)
            configure_catalog(api,rows)
            for flags in [(),("--bundled",)]:
                def debug(binary):
                    return json.loads(api.run(binary,"debug","models",*flags).stdout)
                self.assertEqual(debug(BIN),debug(REFERENCE))
            expected=custom_session(api,REFERENCE)
            self.assertEqual(expected[1:],("first","first",{"effort":"low"},True,"You are custom-123."))
            self.assertEqual(custom_session(api,BIN),expected)

    def test_invalid_catalog_rejected_before_requests_bundled_still_works(self):
        with Api(fixture) as api:
            configure_catalog(api,[])
            for value in ['{"models":[]}', '{', '{"models":[{}]}']:
                (api.codex/"models.json").write_text(value)
                for binary in (REFERENCE,BIN):
                    result=api.run(binary,"debug","models",check=False)
                    self.assertEqual(result.returncode,1)
                    self.assertIn("model_catalog_json",result.stderr)
                    self.assertTrue(json.loads(api.run(binary,"debug","models","--bundled").stdout)["models"])
            self.assertEqual(api.requests,[])

    def test_generic_models_namespaces_and_longest_prefix(self):
        for model in ["custom-provider","gpt-5.5-2026","vendor_2/gpt-5.5","nested/name/gpt-5.5"]:
            with self.subTest(model=model):
                self.assertEqual(sample(BIN,model),sample(REFERENCE,model))

    def test_update_plan_is_configured_independently(self):
        for model in ["gpt-5.5","custom-model"]:
            with self.subTest(model=model):
                self.assertEqual(sample(BIN,model,True),sample(REFERENCE,model,True))

    def test_collaboration_defaults_and_custom_instructions(self):
        for model in ["gpt-5.5","gpt-6.3-astra"]:
            with self.subTest(model=model):
                self.assertEqual(modes(BIN,model),modes(REFERENCE,model))


if __name__=="__main__":
    unittest.main(verbosity=2)
