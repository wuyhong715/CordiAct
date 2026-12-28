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


def gateway(api,status=200,url=None,redirect=None):
    calls=[]
    rows=custom_rows(api)
    def serve(path,headers):
        calls.append((path,headers.get("authorization"),headers.get("originator")))
        if redirect:
            return 302,{"Location":redirect},b""
        return status,{"ETag":'"test"'},json.dumps({"models":rows}).encode()
    api.server.catalog=serve
    api.env["FIXTURE_TOKEN"]="fixture-directory-token"
    config=api.codex/"config.toml"
    value=config.read_text().replace('model = "gpt-5.5"','')
    location=url or api.url+"/index?route=local"
    config.write_text(value.replace('[model_providers.fixture]',f'''[model_providers.fixture]
env_key = "FIXTURE_TOKEN"
model_catalog_url = "{location}"'''))
    return calls


def debug_models(api,binary):
    return json.loads(api.run(binary,"debug","models").stdout)["models"]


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

    def test_gateway_catalog_debug_editor_default_cache_and_identity(self):
        with Api(fixture) as a:
            calls=gateway(a)
            expected=debug_models(a,REFERENCE)
            self.assertEqual(debug_models(a,REFERENCE),expected)
            self.assertEqual(len(calls),1)
            self.assertEqual([m["slug"] for m in expected],["second","private","other","first"])
            self.assertEqual(debug_models(a,BIN),expected)
            self.assertEqual(debug_models(a,BIN),expected)
            self.assertEqual(len(calls),2)
            self.assertEqual(calls[0][:2],calls[1][:2])
            self.assertEqual(calls[1][:2],("/v1/index?route=local&client_version=0.181.0-alpha.32","Bearer fixture-directory-token"))
            cache=a.codex/"models_cache.json"
            self.assertEqual(cache.stat().st_mode & 0o777,0o600)
            self.assertNotIn(a.env["FIXTURE_TOKEN"],cache.read_text())
            doc=json.loads(cache.read_text())
            self.assertEqual(doc["etag"],'"test"')
            doc["fetched_at"]="2001-01-01T00:00:00Z"
            cache.write_text(json.dumps(doc))
            self.assertEqual(debug_models(a,BIN),expected)
            self.assertEqual(len(calls),3)
            a.env["FIXTURE_TOKEN"]="rotated"
            self.assertEqual(debug_models(a,BIN),expected)
            self.assertEqual(calls[-1][1],"Bearer rotated")
            self.assertEqual(custom_session(a,BIN),custom_session(a,REFERENCE))
            self.assertIn("fixture",[call[2] for call in calls])
            configure_catalog(a,expected[:1])
            before=len(calls)
            for binary in (BIN,REFERENCE):
                self.assertEqual(debug_models(a,binary),expected[:1])
            self.assertEqual(len(calls),before)

    def test_gateway_failure_has_no_bundled_fallback_explicit_name_works(self):
        for binary in (REFERENCE,BIN):
            with Api(fixture) as a:
                calls=gateway(a,503)
                self.assertEqual(debug_models(a,binary),[])
                with Editor(a,binary) as e:
                    e.initialize()
                    self.assertEqual(e.call("model/list")["data"],[])
                    err=e.call("thread/start",cwd=str(a.ws),expected_error=-32600)
                    self.assertIn("No models are available",err["message"])
                    e.turn(e.start(model="explicit-test"))
                    e.complete()
                    self.assertEqual(a.requests[-1]["model"],"explicit-test")
                self.assertTrue(calls)

    def test_catalog_never_follows_redirect_or_sends_key_to_other_origin(self):
        with Api(fixture) as other:
            unexpected=gateway(other)
            with Api(fixture) as a:
                hits=gateway(a,redirect=other.url+"/index")
                self.assertEqual(debug_models(a,BIN),[])
                self.assertTrue(hits)
            with Api(fixture) as a:
                gateway(a,url=other.url+"/index")
                p=a.run(BIN,"debug","models",check=False)
                self.assertEqual(p.returncode,1)
                self.assertIn("same origin",p.stderr)
            self.assertEqual(unexpected,[])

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
