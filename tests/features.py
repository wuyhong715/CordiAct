"""User feature switches and the release's public feature catalog."""
import json
import tomllib
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api

NAMES = ["goals", "default_mode_request_user_input", "multi_agent_v2",
         "multi_agent", "request_permissions_tool", "exec_permission_approvals", "memories"]
METHOD = "experimentalFeature/list"


def catalog(binary):
    with Api(lambda r, n: 500) as api, Editor(api, binary) as e:
        e.initialize()
        tid = e.start(config={"features.goals": False, "features.multi_agent_v2": True})
        results = [e.call(METHOD, names=NAMES + ["not_present", "memories"])]
        for opts in [dict(names=[]), dict(names=NAMES, limit=0),
                     dict(names=NAMES, compact=True, cursor="2", limit=2),
                     dict(names=NAMES, compact=True, cursor=str(len(NAMES))),
                     dict(names=NAMES, threadId=tid, compact=True)]:
            results.append(e.call(METHOD, **opts))
        for bad in ["invalid", "-1", "88"]:
            results.append(e.call(METHOD, names=NAMES, cursor=bad, expected_error=-32600))
        result = api.run(binary, "features", "enable", "memories")
        results.append(result.stdout)
        results.append(e.call(METHOD, names=NAMES, threadId=tid, compact=True))
        assert not api.requests
        return results


def writes(binary):
    with Api(lambda r, n: 500) as api:
        path = api.codex / "config.toml"
        path.write_text(path.read_text() + """
# preserve me
[features.multi_agent_v2]
enabled = false
max_concurrent_threads_per_session = 2
""")
        rows = []
        for action, feature in [("enable", "multi_agent_v2"), ("disable", "multi_agent_v2"),
                                ("disable", "goals"), ("enable", "memories"), ("disable", "memories")]:
            response = api.run(binary, "features", action, feature)
            current = path.read_text()
            assert "# preserve me" in current
            rows.append((response.stdout, tomllib.loads(current)["features"]))
        flags = api.run(binary, "features", "list").stdout.splitlines()
        rows.append([line.split() for line in flags if line.split()[0] in NAMES])
        assert not api.requests
        return rows


class Switches(unittest.TestCase):
    def test_all_linux_release_flags(self):
        def listing(binary):
            with Api(None) as api, Editor(api,binary) as e:
                e.initialize()
                rows=e.call(METHOD)
                assert len(rows["data"])==255
                return [rows,e.call(METHOD,limit=60,cursor="103",compact=True),
                        api.run(binary,"features","list",*([] if binary==REFERENCE else ["--disable","plugins"])).stdout]
        self.assertEqual(listing(REFERENCE),listing(BIN))

    def test_catalog_and_loaded_thread_refresh(self):
        expected = catalog(REFERENCE)
        self.assertEqual(len(expected[0]["data"]), len(NAMES))
        self.assertEqual(catalog(BIN), expected)

    def test_atomic_cli_config_and_structured_flag(self):
        self.assertEqual(writes(BIN), writes(REFERENCE))

    def test_invalid_feature_has_no_effect_and_temporary_flags_do_not_persist(self):
        with Api(lambda r, n: 500) as api:
            path = api.codex / "config.toml"
            original = path.read_bytes()
            for name in ["unknown", "memories.enabled", "multi_agent_v2.enabled", "network_proxy.invalid"]:
                proc = api.run(BIN, "features", "enable", name, check=False)
                self.assertNotEqual(proc.returncode, 0)
            current = api.run(BIN, "features", "list", "--enable", "memories", "--json")
            rows = json.loads(current.stdout)
            self.assertEqual(len(rows),255)
            self.assertTrue(set(NAMES).issubset({r["name"] for r in rows}))
            self.assertTrue(next(row for row in rows if row["name"] == "memories")["enabled"])
            self.assertEqual(path.read_bytes(), original)
            self.assertFalse(api.requests)

    def test_editor_projection_exposes_only_nested_enabled_bit(self):
        with Api(lambda r, n: 500) as api:
            path = api.codex / "config.toml"
            path.write_text(path.read_text() + """
[features.multi_agent_v2]
enabled = true
root_agent_usage_hint_text = "custom-agent-hint"
""")
            with Editor(api) as e:
                e.initialize()
                listing = e.call(METHOD, names=["multi_agent_v2"], compact=True)
                self.assertEqual(listing["states"], [["multi_agent_v2", "stable", True, False]])
                self.assertNotIn("custom-agent-hint", str(e.call("config/read", includeLayers=True)))
                e.call(METHOD, threadId="not-loaded", expected_error=-32600)
                e.call(METHOD, names="goals", expected_error=-32602)
                self.assertFalse(api.requests)


if __name__ == "__main__":
    unittest.main(verbosity=2)
