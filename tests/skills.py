"""Compare skill selection and activation with the pinned official agent."""
import json
import tomllib
import unittest

from app_server import Editor,content
from parity import BIN, REFERENCE
from responses import Api,message,sse
from tui import Tty


def mock(_req,n):
    return sse([message("response-"+str(n))],n)


def skill(api, name="testing", text="BODY-ONLY", user=False):
    root = api.codex if user else api.ws/".agents"
    path=root/"skills"/name/"SKILL.md"
    path.parent.mkdir(parents=True,exist_ok=True)
    path.write_text('---\nname: '+name+'\ndescription: "test skill"\n---\n'+text+'\n')
    return path


def documents(req,path):
    return [part["text"].replace(str(path),"<file>")
            for msg in req["input"] if msg.get("role")=="user"
            for part in msg["content"] if part.get("text","").startswith("<skill>")]


def exercise(binary):
    with Api(mock) as api:
        path=skill(api)
        with Editor(api,binary) as e:
            e.initialize()
            row=next(s for s in e.call("skills/list")["data"][0]["skills"] if s["name"]=="testing")
            assert row.pop("path")==str(path)
            tid=e.start()
            e.turn(tid,"use $testing here")
            e.complete()
            first=documents(api.requests[-1],path)
            assert len(first)==1 and "BODY-ONLY" in first[0]
            raw=[dict(type="skill",name="testing",path=str(path)),*content("test 2")]
            e.call("turn/start",threadId=tid,input=raw)
            e.complete()
            second=documents(api.requests[-1],path)
            assert len(second)==2
            raw=[*content("my input"),dict(type="mention",name="testing",path=str(path))]
            e.call("turn/start",threadId=tid,input=raw)
            e.complete()
            assert documents(api.requests[-1],path)==second
            return row,first,second


def toggle(binary):
    with Api(mock) as api:
        path=skill(api)
        file=api.codex/"config.toml"
        file.write_text("# preserve local notes\n"+file.read_text())
        with Editor(api,binary) as e:
            e.initialize()
            result=[]
            for selector,value in [(dict(path=str(path)),False),(dict(name="testing"),True),
                                   (dict(path=str(path)),True),(dict(name="testing"),False),
                                   (dict(name="testing"),True)]:
                reply=e.call("skills/config/write",**selector,enabled=value)
                catalog=e.call("skills/list",forceReload=True)["data"][0]["skills"]
                active=next(r["enabled"] for r in catalog if r["name"]=="testing")
                result.append((reply,active))
                cfg=tomllib.loads(file.read_text())
                assert cfg["model_provider"]=="fixture"
                assert "preserve local notes" in file.read_text()
            return result


class Skills(unittest.TestCase):
    def test_release_catalog_and_default_instructions(self):
        def snapshot(api,binary):
            with Editor(api,binary) as editor:
                editor.initialize()
                rows=editor.call("skills/list")["data"][0]["skills"]
            catalogs=[]
            for flags in [[],["--disable","omit_skill_descriptions"],["-m","gpt-6.3-astra"],
                          ["-c","skills.bundled.enabled=false"]]:
                items=json.loads(api.run(binary,*flags,"debug","prompt-input","task").stdout)
                catalogs.append(next(v["text"] for i in items for v in i.get("content",[])
                                     if v.get("text","").startswith("<skills_instructions>")))
            self.assertFalse(api.requests)
            return rows,catalogs

        with Api(None) as api:
            skill(api,"testing")
            skill(api,"example",user=True)
            actual=snapshot(api,BIN)
            self.assertEqual(snapshot(api,REFERENCE),actual)
            system=[s for s in actual[0] if s["scope"]=="system"]
            self.assertEqual(len(system),6)
            self.assertNotIn("review-agent:",actual[1][0])
            self.assertNotIn("BODY-ONLY",str(actual))
            self.assertNotIn("imagegen:",actual[1][-1])

    def test_text_explicit_and_generic_mention_match_release(self):
        self.assertEqual(exercise(BIN),exercise(REFERENCE))

    def test_linked_skills_and_generated_questions_match_release(self):
        def turns(binary):
            with Api(mock) as api:
                path=skill(api)
                skill(api,"home","HOME-BODY")
                with Editor(api,binary) as e:
                    e.initialize()
                    tid=e.start()
                    decisions=[]
                    for value in ["> Re: $testing\n> more $testing\nanswer", "$HOME $home",
                                  "[$testing](app://testing)", "[$alias](skill://"+str(path)+")",
                                  "[$testing]("+str(path)+")", "[$testing](missing)",
                                  "$testing.txt", "var$testing", "\\$testing"]:
                        e.turn(tid,value)
                        e.complete()
                        decisions.append(len(documents(api.requests[-1],path)))
                    return decisions
        self.assertEqual(turns(BIN),turns(REFERENCE))

    def test_selector_edits_and_notifications(self):
        self.assertEqual(toggle(BIN),toggle(REFERENCE))
        with Api(mock) as api:
            path=skill(api)
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                for invalid in [{},{"name":"  "},{"path":"relative"},{"path":str(path),"name":"testing"}]:
                    e.call("skills/config/write",enabled=False,expected_error=-32602,**invalid)
                e.call("skills/config/write",name="testing",enabled=False)
                e.wait("skills/changed")
                e.turn(tid,"use $testing")
                e.complete()
                self.assertNotIn("BODY-ONLY",json.dumps(api.requests[-1]))
                self.assertNotIn("test skill",json.dumps(api.requests[-1]))
                e.call("skills/config/write",name="testing",enabled=True)
                e.turn(tid,"now use $testing")
                e.complete()
                self.assertEqual(len(documents(api.requests[-1],path)),1)

    def test_disabled_untrusted_and_arbitrary_paths(self):
        with Api(mock) as api:
            path=skill(api)
            skill(api,"private","user-skill",user=True)
            alt=api.ws/"not-a-skill"
            alt.write_text("DO-NOT-READ")
            symlink=api.ws/".agents/skills/link"
            symlink.mkdir()
            (symlink/"SKILL.md").symlink_to(alt)
            with Editor(api) as e:
                e.initialize()
                tid=e.start()
                for other in [alt,path.parent,symlink/"SKILL.md"]:
                    e.call("turn/start",threadId=tid,input=[dict(type="skill",name="testing",path=str(other)),*content("check")])
                    e.complete(expected="failed")
                self.assertFalse(api.requests)
            cfg=api.codex/"config.toml"
            cfg.write_text(cfg.read_text().replace('= "trusted"','= "untrusted"'))
            api.run(BIN,"exec","use $testing and $private")
            self.assertNotIn("BODY-ONLY",json.dumps(api.requests[-1]))
            self.assertIn("user-skill",json.dumps(api.requests[-1]))

    def test_terminal_selection_and_undo(self):
        with Api(mock) as api:
            path=skill(api)
            with Tty(api) as t:
                t.expect("开始编程对话")
                t.send("执行 $tes")
                t.expect("选择技能")
                t.expect("$testing")
                t.send("\t")
                t.expect("执行 $testing")
                t.send("\x1a")
                t.expect("选择技能")
                t.expect("$testing")
                t.send("\r")
                t.expect("执行 $testing")
                self.assertFalse(api.requests)
                t.send("一次\r")
                t.expect("response-1")
                t.expect("默认模式")
                self.assertEqual(len(documents(api.requests[-1],path)),1)
                t.exit()

    def test_bounded_body_and_history_round_trip(self):
        with Api(mock) as api,Editor(api) as e:
            path=skill(api,text="中"*4000+"not-sent")
            e.initialize()
            tid=e.start()
            e.turn(tid,"调用 $testing 和 $testing")
            e.complete()
            rows=documents(api.requests[-1],path)
            self.assertEqual(len(rows),1)
            self.assertNotIn("not-sent",rows[0])
            self.assertNotIn("\ufffd",rows[0])
            e.call("thread/unsubscribe",threadId=tid)
            e.call("thread/resume",threadId=tid)
            e.turn(tid,"follow up")
            e.complete()
            self.assertEqual(documents(api.requests[-1],path),rows)
            data=e.call("thread/turns/list",threadId=tid)
            self.assertNotIn("<skill>",json.dumps(data))
            e.call("thread/compact/start",threadId=tid)
            e.wait("thread/compacted")
            e.complete()
            e.turn(tid,"after compaction")
            e.complete()
            self.assertFalse(documents(api.requests[-1],path))
            self.assertIn("调用 $testing",json.dumps(api.requests[-1],ensure_ascii=False))


if __name__ == "__main__":
    unittest.main(verbosity=2)
