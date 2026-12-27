"""Pinned catalog, fallback metadata, mode presets and prompt rendering."""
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


class Models(unittest.TestCase):
    maxDiff=1800

    def test_catalog_and_modes_match_official_order_and_fields(self):
        self.assertEqual(catalog(BIN),catalog(REFERENCE))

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
