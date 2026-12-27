"""Pseudo-terminal sessions over embedded, Unix and TCP v2 transports."""
import json
import threading
import unittest
from app_server import Editor
from attachments import fixtures
from parity import BIN, REFERENCE, PATCH
from remote import listener, tcp
from responses import Api, function, message, patch, sse
from tui import Tty, reply, users


def visible(api, n=-1):
    return users(api.requests[n])[-1]


class RemoteUI(unittest.TestCase):
    def test_embedded_new_switch_search_and_fork(self):
        with Api(reply) as api:
            with Tty(api,"agents","--no-daemon") as ui:
                ui.expect("代理指挥中心")
                ui.send("n")
                ui.expect("开始编程对话")
                ui.send("first project\r")
                ui.expect("中文回答1")
                ui.idle()
                ui.send("/rename 任务甲\r")
                ui.expect("任务甲")
                ui.exit()
            with Tty(api,"agents","--no-daemon") as ui:
                ui.expect("任务甲")
                ui.send("/任务乙")
                ui.expect("找不到匹配的会话")
                ui.send("\x15\x1b")
                ui.expect("任务甲")
                ui.send("\r")
                ui.expect("中文回答1")
                ui.idle()
                ui.send("/fork\r")
                ui.idle()
                ui.send("follow up\r")
                ui.expect("中文回答2")
                ui.exit()
            self.assertIn("first project",users(api.requests[-1]))
            self.assertEqual(visible(api),"follow up")
            self.assertEqual(len(list((api.codex/"sessions").rglob("*.jsonl"))),2)

    def test_real_server_and_port_ws_unix_image_and_reasoning(self):
        for binary in (REFERENCE,BIN):
            with self.subTest(binary=binary),Api(reply) as api:
                fixtures(api)
                endpoint=tcp() if binary==REFERENCE else "unix://"+str(api.codex/"session.sock")
                with listener(api,binary,endpoint), Tty(api,"--remote",endpoint,"-C",str(api.ws),
                                                     "-i","pixel.png","--","look") as ui:
                    ui.expect("中文回答1")
                    ui.idle()
                    ui.send("/effort low\r")
                    ui.expect("low")
                    ui.idle()
                    ui.send("second message\r")
                    ui.expect("中文回答2")
                    ui.exit()
                self.assertEqual(visible(api),"second message")
                first=api.requests[0]
                self.assertEqual(len([c for i in first["input"] for c in i.get("content",[])
                                     if c.get("type")=="input_image" and c["image_url"].startswith("data:image/")]),1)
                self.assertEqual(api.requests[-1]["reasoning"]["effort"],"low")

    def test_plan_to_fresh_thread_keeps_only_the_approved_plan(self):
        from proposals import BLOCK, plans
        def model(_,n):
            return sse([message(BLOCK if n==1 else "implemented",item=f"m{n}")],n)
        url=tcp()
        with Api(model) as a,listener(a,BIN,url),Tty(a,"--remote",url) as ui:
            ui.expect("开始编程对话")
            ui.send("/plan private request\r")
            ui.expect("是否执行这份方案")
            ui.send("2\r")
            ui.expect("implemented")
            ui.exit()
            first,second=a.requests
            self.assertNotEqual(first["prompt_cache_key"],second["prompt_cache_key"])
            self.assertEqual(plans(second),["# 方案\n- Do A.\n"])
            self.assertNotIn("private request",json.dumps(second["input"]))
            self.assertEqual(visible(a),"Implement the plan.")

    def test_approval_patch_decline_and_plan_question(self):
        question={**function("request_user_input","ask",questions=[dict(
            id="choice",header="Style",question="What theme?",options=[
                dict(label="Light",description="light"),dict(label="Dark",description="dark")])]),
            "namespace":"message_user"}
        items=[function("exec_command","cmd",cmd="printf approved",justification="local fixture",
                        sandbox_permissions="require_escalated"),patch(PATCH),message("actions done"),
               question,message("decision saved")]
        url=tcp()
        with Api(lambda _,n:sse([items[n-1]],n)) as api, listener(api,BIN,url):
            with Tty(api,"--remote",url,"-s","read-only","-a","on-request","go") as ui:
                ui.expect("printf approved")
                ui.send("\x1b[200~yes\x1b[201~")
                ui.expect("请手动输入答复")
                self.assertEqual(len(api.requests),1)
                ui.send("yes\r")
                ui.expect("+Hello")
                ui.send("\r")
                ui.expect("actions done")
                ui.idle()
                ui.send("/plan choose one\r")
                ui.expect("What theme?")
                ui.send("2\r")
                ui.expect("decision saved")
                ui.exit()
            self.assertFalse((api.ws/"note.txt").exists())
            self.assertIn("approved",next(i["output"] for i in api.requests[1]["input"]
                                          if i.get("type")=="function_call_output"))
            output=next(i["output"] for i in api.requests[-1]["input"] if i.get("call_id")=="ask"
                        and i.get("type")=="function_call_output")
            self.assertEqual(json.loads(output)["answers"]["choice"]["answers"],["Dark"])

    def test_revert_restores_draft_without_submitting(self):
        url=tcp()
        with Api(reply) as a,listener(a,BIN,url),Tty(a,"--remote",url,"original") as ui:
            ui.expect("中文回答1")
            ui.idle()
            ui.send("redo\r")
            ui.expect("中文回答2")
            ui.idle()
            ui.send("/rewind\r")
            ui.expect("回退到所选消息之前")
            ui.send("\r")
            ui.expect("已回退对话")
            ui.expect("redo")
            self.assertEqual(len(a.requests),2)
            ui.send(" changed\r")
            ui.expect("中文回答3")
            ui.exit()
            self.assertEqual(visible(a),"redo changed")
            self.assertNotIn("redo",users(a.requests[-1]))

    def test_interactive_steer_and_queue_do_not_duplicate(self):
        started,release=threading.Event(),threading.Event()
        def respond(_,n):
            if n==1:
                started.set()
                release.wait(12)
            return sse([message(f"reply{n}",item=f"item{n}")],n)
        url=tcp()
        with Api(respond) as a,listener(a,BIN,url),Tty(a,"--remote",url,"initial") as ui:
            try:
                self.assertTrue(started.wait(10))
                ui.send("correct this\r")
                ui.expect("correct this")
                ui.send("later\t")
                ui.expect("已加入下一轮")
            finally:
                release.set()
            ui.expect("reply3")
            ui.exit()
            self.assertEqual([visible(a,n) for n in range(3)],["initial","correct this","later"])
            self.assertEqual(len(a.requests),3)

    def test_active_approval_can_be_resumed_from_command_center(self):
        def respond(_,n):
            request=function("exec_command","cmd",cmd="printf confirmed",
                             justification="confirm",sandbox_permissions="require_escalated")
            return sse([request if n==1 else message("finished once")],n)
        with Api(respond) as a:
            path=a.codex/"interactive.sock"
            url="unix://"+str(path)
            with listener(a,BIN,url):
                with Editor(a,socket=path) as e:
                    e.initialize(experimental=True)
                    tid=e.start(approvalPolicy="on-request")
                    e.turn(tid,"one active task")
                    e.wait("item/commandExecution/requestApproval")
                with Tty(a,"agents","--remote",url) as ui:
                    ui.expect("等待审批")
                    ui.send("\r")
                    ui.expect("printf confirmed")
                    ui.send("yes\r")
                    ui.expect("finished once")
                    ui.exit()
                self.assertEqual(len(a.requests),2)


if __name__=="__main__":
    unittest.main(verbosity=2)
