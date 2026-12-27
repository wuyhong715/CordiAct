"""MCP inventory, server scope, raw editor requests and input routing."""
import json
import unittest
from app_server import Editor
from dynamic_tools import isolate
from elicitation import CONTENT, METHOD, fixture, setup
from mcp import configure
from parity import BIN, REFERENCE
from responses import Api

LIST = "mcpServerStatus/list"
READ = "mcpServer/resource/read"
CALL = "mcpServer/tool/call"
STATUS = "mcpServer/startupStatus/updated"
ARGS = dict(server="fixture", tool="count_letters", arguments={"word":"work"})


def inventory(binary):
    with Api(fixture) as api:
        log = configure(api)
        with (api.codex / "config.toml").open("a") as cfg:
            cfg.write('[mcp_servers.inactive]\nenabled=false\ncommand="/missing/sample"\n')
        with Editor(api, binary) as e:
            e.initialize()
            global_page = e.call(LIST, limit=1)
            assert global_page["nextCursor"] == "1"
            assert global_page["data"][0]["runtimeStatus"] is None
            tid = e.start()
            rows = [e.call(LIST, threadId=tid, **args) for args in [
                {}, dict(detail="toolsAndAuthOnly"), dict(serverName="fixture"),
                dict(serverName="fixture", connectorId="other"), dict(cursor="1"),
                dict(serverName="fixture", environmentId="local"), dict(serverName="missing")]]
            row = rows[0]["data"][0]
            assert list(row["tools"]) == ["count_letters"]
            assert row["runtimeStatus"] == "connected" and row["resources"][0]["name"] == "sample"
            assert rows[1]["data"][0]["resources"] == []
            assert rows[3]["data"][0]["tools"] == {}
            assert rows[4]["data"][0]["runtimeStatus"] == "disabled"
            assert rows[5]["data"] == rows[6]["data"] == []
            for bad in [dict(cursor="bad"), dict(cursor="10"), dict(environmentId="local")]:
                e.call(LIST, threadId=tid, expected_error=-32600, **bad)
            states=[f["params"]["status"] for f in e.frames if f.get("method")==STATUS
                    and f["params"]["threadId"]==tid and f["params"]["name"]=="fixture"]
            assert states == ["starting","ready"], states
            assert not api.requests
            assert str(log) not in json.dumps(e.frames)
            if binary==BIN:
                assert log.read_text().splitlines().count("tools/list")==4
            return global_page, rows


def direct(binary, elicit):
    with Api(fixture) as api:
        if elicit:
            replies = setup(api)
        else:
            configure(api,mode="prompt")
        with Editor(api,binary) as e:
            e.initialize()
            tid = e.start(approvalPolicy="on-request")
            context = dict(threadId=tid, server="fixture", uri="fixture://notes")
            resource = e.call(READ, **context)
            assert resource["contents"][0]["text"]=="MCP_RESOURCE_MARKER"
            e.call(READ, **context, _meta={"threadId":"other"}, expected_error=-32600)
            rid = e.begin(CALL, threadId=tid, **ARGS)
            if elicit:
                req = e.wait(METHOD)
                assert req["params"]["threadId"]==tid and req["params"]["turnId"] is None
                e.send(dict(id=req["id"],result={"action":"accept","content":CONTENT,"_meta":None}))
            result = e.wait(reply=rid)["result"]
            assert result["content"][0]["text"] == ("accept" if elicit else "4")
            if elicit:
                assert json.loads(replies.read_text())["content"]==CONTENT
            e.call(CALL,threadId=tid, **{**ARGS,"tool":"not_allowed"}, expected_error=-32603)
            assert not api.requests
            return result,resource


class McpEditor(unittest.TestCase):
    def test_filtered_inventory_and_registration_scope_match_release(self):
        self.assertEqual(inventory(BIN),inventory(REFERENCE))

    def test_explicit_editor_action_and_standalone_inputs(self):
        for elicit in [False,True]:
            with self.subTest(elicit=elicit):
                self.assertEqual(direct(BIN,elicit),direct(REFERENCE,elicit))

    def test_isolated_thread_has_no_server_connections(self):
        with Api(fixture) as api:
            log=configure(api)
            with Editor(api) as e:
                e.initialize(experimental=True)
                tid=e.call("thread/start",**isolate(e))["thread"]["id"]
                self.assertEqual(e.call(LIST,threadId=tid)["data"],[])
                e.call(CALL,threadId=tid,**ARGS,expected_error=-32603)
                e.call(READ,threadId=tid,server="fixture",uri="fixture://notes",expected_error=-32603)
                self.assertFalse(log.exists())

    def test_tools_only_does_not_fetch_resources(self):
        with Api(fixture) as api:
            log=configure(api)
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                e.call(LIST,threadId=tid,detail="toolsAndAuthOnly")
                self.assertNotIn("resources/",log.read_text())
                self.assertEqual(e.call(READ,server="fixture",uri="fixture://notes")["originCallId"],None)


if __name__=="__main__":
    unittest.main(verbosity=2)
