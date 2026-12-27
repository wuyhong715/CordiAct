"""Codex turn-level diffs come from applied patches, independent of Git status."""
import json
import unittest

from app_server import Editor
from parity import BIN, REFERENCE
from permissions import sequence
from responses import Api, message, patch


def edit(text, n):
    return patch("*** Begin Patch\n" + text + "\n*** End Patch", f"patch-{n}")


ADD = "*** Add File: story.txt\n+one"
UPDATE = "*** Update File: story.txt\n@@\n-one\n+two"
REMOVE = "*** Delete File: story.txt"
MOVE = "*** Update File: story.txt\n*** Move to: 新文件.txt\n@@\n-two\n+three"
RENAME = "*** Update File: 新文件.txt\n*** Move to: other.txt\n@@\n-three\n+four"


def notifications(editor):
    return [f["params"]["diff"] for f in editor.frames if f.get("method")=="turn/diff/updated"]


def apply(binary, steps, story=None, mode="workspace-write"):
    tasks=[edit(p,n) for n,p in enumerate(steps)]
    with Api(sequence(*tasks,message("done"))) as api,Editor(api,binary) as e:
        if story is not None:
            (api.ws/"story.txt").write_text(story)
        e.initialize()
        tid=e.start(sandbox=mode)
        turn=e.turn(tid,"edit story")
        e.complete()
        edits=[]
        for f in e.frames:
            p=f.get("params",{})
            if f.get("method")=="turn/diff/updated":
                assert (p["threadId"],p["turnId"])==(tid,turn)
            if f.get("method")=="item/completed" and p["item"]["type"]=="fileChange":
                for change in p["item"]["changes"]:
                    edits.append((change["kind"]["type"],change["diff"].replace(str(api.ws),"<root>")))
        return notifications(e),edits


class Diff(unittest.TestCase):
    def test_turn_and_item_previews_match_release(self):
        for operations,initial in [
            ([ADD,UPDATE],None),
            ([ADD,UPDATE,REMOVE],None),
            ([UPDATE,MOVE,RENAME],"one\n"),
            ([REMOVE,ADD],"prior\n"),
        ]:
            with self.subTest(steps=len(operations),initial=initial):
                expected=apply(REFERENCE,operations,initial)
                self.assertTrue(expected[0])
                self.assertEqual(apply(BIN,operations,initial),expected)
        self.assertEqual(apply(BIN,[ADD,REMOVE])[0][-1],"")

    def test_committed_prefix_and_no_model_or_history_leak(self):
        partial="*** Update File: story.txt\n@@\n-one\n+new\n*** Update File: other.txt\n@@\n-not found\n+impossible"
        with Api(sequence(edit(partial,1),message("done"))) as api,Editor(api) as e:
            (api.ws/"story.txt").write_text("private-unchanged-line\none\n")
            (api.ws/"other.txt").write_text("other text\n")
            e.initialize()
            tid=e.start(sandbox="workspace-write")
            e.turn(tid,"go")
            e.complete()
            diff=notifications(e)[-1]
            self.assertIn("+new",diff)
            self.assertIn("private-unchanged-line",diff)
            self.assertNotIn("other.txt",diff)
            self.assertNotIn("private-unchanged-line",json.dumps(api.requests))
            self.assertNotIn("private-unchanged-line","".join(
                p.read_text() for p in api.codex.rglob("rollout-*.jsonl")))

    def test_denied_edit_produces_no_diff(self):
        with Api(sequence(edit(ADD,1),message("done"))) as api,Editor(api) as e:
            e.initialize()
            tid=e.start()
            e.turn(tid,"go")
            e.complete()
            self.assertEqual(notifications(e),[])
            self.assertFalse((api.ws/"story.txt").exists())

    def test_starting_a_new_turn_resets_the_baseline(self):
        with Api(sequence(edit(ADD,1),message("created"),edit(UPDATE,2),
                          message("updated",item="m2"))) as api,Editor(api) as e:
            e.initialize()
            tid=e.start(sandbox="workspace-write")
            for value in ("create","update"):
                e.turn(tid,value)
                e.complete()
            latest=notifications(e)[-1]
            self.assertIn("-one\n+two",latest)
            self.assertNotIn("new file mode",latest)

    def test_large_patch_uses_stdin(self):
        value="hello"*40000
        with Api(sequence(edit("*** Add File: large\n+"+value,1),message("done"))) as api:
            api.run(BIN,"exec","-s","workspace-write","create a large file")
            self.assertEqual((api.ws/"large").read_text(),value+"\n")


if __name__=="__main__":
    unittest.main(verbosity=2)
