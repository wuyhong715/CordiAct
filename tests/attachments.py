"""Model-facing local attachments, debug input and editor media on 0.180.0."""
import base64
import json
import unittest
from app_server import Editor
from parity import BIN, REFERENCE, code, message, sse
from responses import Api
from tui import reply

PNG="iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
WAV="UklGRiQAAABXQVZFZm10IBAAAAABAAEAQB8AAIA+AAACABAAZGF0YQAAAAA="


def fixtures(api):
    (api.ws/"pixel.png").write_bytes(base64.b64decode(PNG))
    (api.ws/"empty.wav").write_bytes(base64.b64decode(WAV))
    (api.ws/"invalid").write_text("This is not an image")
    (api.ws/"AGENTS.md").write_text("Project instructions.")


def debug(api, binary, model, args):
    p=api.run(binary,"-m",model,"-c",'developer_instructions="Use examples."',"debug","prompt-input",*args)
    rows=json.loads(p.stdout)
    for row in rows:
        assert row.pop("id")
        if row["type"]=="additional_tools":
            for namespace in row["tools"]:
                for tool in namespace.get("tools",[]):
                    if namespace.get("name")=="functions" and tool.get("name")=="exec":
                        # Isolate implementation differs. Require the entire remaining declaration.
                        tool["description"]=tool["description"].replace(
                            "fresh, isolated QuickJS WebAssembly runtime","fresh V8 isolate")
        if row["type"]!="message": continue
        meta=row["internal_chat_message_metadata_passthrough"]
        assert meta.pop("create_time")>0
        assert len(row["content"])==len(meta["content_item_metadata"])==len(meta["content_item_kinds"])
        for part in row["content"]:
            if part.get("text","").startswith("<environment_context>"):
                # CordiAct also masks its private state. Keep the actual mask
                # in the request and compare every other declared rule.
                part["text"]=part["text"].replace(f'<entry access="deny"><path>{api.codex}</path></entry>',"")
    return rows


class Attachments(unittest.TestCase):
    def test_debug_no_provider_request(self):
        with Api(None) as api:
            fixtures(api)
            cases=[("gpt-5.5",[]),("gpt-5.4",[""]),("gpt-5.5",["a\rb\r\n","-i","pixel.png","missing","invalid"]),
                   ("gpt-6.3-astra",["example","--image","pixel.png"]),("gpt-5.6-sol",["example"])]
            for model,args in cases:
                with self.subTest(model=model,args=args):
                    self.assertEqual(debug(api,BIN,model,args),debug(api,REFERENCE,model,args))
            self.assertFalse(api.requests)
            self.assertFalse(list(api.codex.glob("sessions/**/*.jsonl")))

    def test_local_media_to_responses(self):
        with Api(reply) as api:
            fixtures(api)
            for model in ["gpt-5.5","gpt-6.3-astra","gpt-5.4"]:
                def send(binary):
                    api.run(binary,"exec","-m",model,"details","-i","pixel.png,missing","invalid","pixel.png")
                    return api.requests[-1]["input"][-1]["content"]
                with self.subTest(model=model):
                    self.assertEqual(send(BIN),send(REFERENCE))

    def test_editor_inline_and_file_references(self):
        with Api(reply) as api:
            fixtures(api)
            for model in ["gpt-5.5","gpt-6.3-astra"]:
                def send(binary):
                    with Editor(api,binary) as editor:
                        editor.initialize(experimental=True)
                        tid=editor.start(model=model)
                        inputs=[dict(type="image",url="data:image/png;base64,"+PNG),
                                dict(type="localImage",path=str(api.ws/"pixel.png")),
                                dict(type="image",fileId="file_example"),
                                dict(type="localAudio",path=str(api.ws/"empty.wav"))]
                        if model=="gpt-6.3-astra":
                            inputs.extend([dict(type="audio",url="data:audio/wav;base64,"+WAV),
                                           dict(type="audio",fileId="file_audio")])
                        inputs.append(dict(type="text",text="inspect",text_elements=[]))
                        editor.call("turn/start",threadId=tid,input=inputs)
                        editor.complete()
                        return api.requests[-1]["input"][-1]["content"]
                with self.subTest(model=model):
                    self.assertEqual(send(BIN),send(REFERENCE))

    def test_code_mode_audio_and_generated_image(self):
        script=f"""
text("start")
audio("data:audio/wav;base64,YXVkaW8=")
audio({{type:"audio",mime_type:"audio/mpeg",data:"YXVkaW8="}})
content([{{type:"audio",mimeType:"audio/mpeg",data:"YXVkaW8="}},{{type:"text",text:"after clip"}}])
audio({{audio_url:"data:audio/wav;base64,{WAV}"}})
image("data:image/png;base64,{PNG}")
generatedImage({{image_url:"data:image/png;base64,{PNG}",output_hint:"Done"}})
try{{ audio("https://example.com/test") }}catch(e){{text(String(e))}}
try{{ image("https://example.com/test") }}catch(e){{text(String(e))}}
try{{ generatedImage({{image_url:"data:image/png;base64,{PNG}", output_hint:5}}) }}catch(e){{text(String(e))}}
text("end")
"""
        def model(req,n):
            return sse([code(script,"example") if n==1 else message("ok")],n)
        def send(binary):
            with Api(model) as api:
                api.run(binary,"exec","--json","--no-subagents","-m","gpt-6.3-astra","testing")
                items,=[i["output"] for i in api.requests[-1]["input"] if i["type"]=="custom_tool_call_output"]
                self.assertRegex(items[0]["text"],r"^Script completed\nWall time [\d.]+ seconds\nOutput:\n$")
                self.assertEqual(items[-1]["text"],"end")
                return items[1:]
        self.assertEqual(send(BIN),send(REFERENCE))

    def test_no_private_media_on_disk_or_wire(self):
        with Api(reply) as api:
            fixtures(api)
            hidden=api.codex/"private.png"
            hidden.write_bytes(base64.b64decode(PNG))
            path=api.ws/"link.png"
            path.symlink_to(hidden)
            api.run(BIN,"exec","inspect","-i","link.png")
            self.assertNotIn(PNG,json.dumps(api.requests))
            for p in api.codex.glob("sessions/**/*.jsonl"):
                self.assertNotIn(PNG,p.read_text())


if __name__=="__main__":
    unittest.main(verbosity=2)
