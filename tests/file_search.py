"""Official grapheme matching, gitignore and session lifecycle through the v2 pipe."""
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api


def files(api):
    src=api.ws/"src"
    src.mkdir()
    for name in ["search.ts","search-test.ts","搜索文件.ts","search-data.json","ignored-search.js","café.ts"]:
        (src/name).write_text("local only")
    (api.ws/".gitignore").write_text("ignored-search.js\n")


def query(binary):
    with Api(None) as api, Editor(api,binary) as editor:
        files(api)
        editor.initialize()
        roots=[str(api.ws)]
        out=[]
        for text in ["search","搜索","caf","src","","absent"]:
            result=editor.call("fuzzyFileSearch",query=text,roots=roots,cancellationToken="picker")
            for row in result["files"]:
                assert row.pop("root")==str(api.ws)
            out.append(result["files"])
        return out


class FileSearch(unittest.TestCase):
    def test_release_parity(self):
        rows=query(BIN)
        self.assertEqual(rows,query(REFERENCE))
        self.assertEqual(len(rows[0]),3)
        self.assertEqual(rows[1][0]["indices"],[4,5])
        self.assertTrue(any(r["match_type"]=="directory" for r in rows[3]))
        self.assertEqual(rows[4:], [[],[]])

    def test_replacement_and_disconnect(self):
        with Api(None) as api, Editor(api) as e:
            files(api)
            roots=[str(api.ws)]
            e.initialize()
            for i in range(73): (api.ws/f"module-{i}.js").touch()
            first=e.begin("fuzzyFileSearch",query="module",roots=roots,cancellationToken="one")
            second=e.begin("fuzzyFileSearch",query="搜索",roots=roots,cancellationToken="one")
            self.assertEqual(e.wait(reply=second)["result"]["files"][0]["file_name"],"搜索文件.ts")
            self.assertIn(len(e.wait(reply=first)["result"]["files"]),(0,50))
            self.assertEqual(len(e.call("fuzzyFileSearch",query="module",roots=roots)["files"]),50)
            self.assertEqual(e.call("fuzzyFileSearch",query="module",roots=[]),{"files":[]})
            e.call("fuzzyFileSearch/sessionStart",sessionId="s",roots=roots,expected_error=-32600)

    def test_incremental_search(self):
        with Api(None) as api, Editor(api) as e:
            files(api)
            e.initialize(experimental=True)
            sid="s"
            e.call("fuzzyFileSearch/sessionStart",sessionId=sid,roots=[str(api.ws)])
            for text in ("search","搜索","café"):
                row=e.begin("fuzzyFileSearch/sessionUpdate",sessionId=sid,query=text)
                for _ in range(12):
                    event=e.wait("fuzzyFileSearch/sessionUpdated")["params"]
                    if event["query"]==text and event["files"]: break
                self.assertEqual(event["sessionId"],sid)
                self.assertEqual(event["query"],text)
                self.assertIn(text,event["files"][0]["file_name"])
                self.assertEqual(e.wait(reply=row)["result"],{})
            e.call("fuzzyFileSearch/sessionStop",sessionId=sid)
            e.call("fuzzyFileSearch/sessionUpdate",sessionId=sid,query="test",expected_error=-32602)
            e.call("fuzzyFileSearch/sessionStart",sessionId=sid,roots=[str(api.ws)])


if __name__ == "__main__":
    unittest.main(verbosity=2)
