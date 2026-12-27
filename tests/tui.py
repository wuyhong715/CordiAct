"""Black-box tests for the alternate screen and the inline Codex composer."""
import base64
import fcntl
import os
import pty
import select
import signal
import struct
import subprocess
import termios
import threading
import time
import unittest

from parity import BIN, PATCH, ROOT
from responses import Api, function, message, patch, sse


class Tty:
    def __init__(self,api,*args):
        self.api=api
        self.fd,child=pty.openpty()
        self.raw=b""
        self.cursor=0
        self.size(92,24)
        self.before=termios.tcgetattr(child)
        try:
            self.proc=subprocess.Popen([BIN,*args],env=api.env,cwd=api.ws,
                stdin=child,stdout=child,stderr=child)
        finally:
            os.close(child)

    def size(self,x,y):
        self.width=x
        fcntl.ioctl(self.fd,termios.TIOCSWINSZ,struct.pack("HHHH",y,x,0,0))
        if hasattr(self,"proc"):
            self.proc.send_signal(signal.SIGWINCH)

    def send(self,data):
        os.write(self.fd,data.encode())

    def expect(self,needle,timeout=12):
        until=time.monotonic()+timeout
        token=needle.encode()
        while time.monotonic()<until:
            index=self.raw.find(token,self.cursor)
            if index>=0:
                self.cursor=index+len(token)
                return
            if select.select([self.fd],[],[],0.1)[0]:
                try:
                    data=os.read(self.fd,32768)
                except OSError:
                    break
                if not data:
                    break
                self.raw+=data
        raise AssertionError((needle,self.raw[-1100:].decode(errors="replace")))

    def idle(self):
        # A streamed reply can paint before turn completion. Request a fresh
        # frame and wait for the idle composer, even if the preceding frame
        # had identical footer text. During a turn Ctrl+D interrupts instead.
        self.cursor=len(self.raw)
        self.size(108 if self.width!=108 else 109,24)
        self.expect("Ctrl+D 退出")

    def exit(self):
        self.idle()
        self.send("\x04")
        self.expect("\x1b[?1049l")
        assert self.proc.wait(timeout=8)==0
        after=termios.tcgetattr(self.fd)
        mask=termios.ICANON|termios.ECHO|termios.ISIG
        assert self.before[3]&mask==after[3]&mask
        if self.api.server.exceptions: raise self.api.server.exceptions[0]

    def __enter__(self): return self
    def __exit__(self,*_):
        if self.proc.poll() is None:
            self.proc.kill()
            self.proc.wait()
        os.close(self.fd)


def reply(req,n):
    return sse([message("中文回答"+str(n))],n)


def users(req):
    return [c.get("text") for item in req["input"] if item.get("role")=="user"
            for c in item.get("content",[]) if c.get("type")=="input_text"]


class Terminal(unittest.TestCase):
    def test_narrow_screen_keeps_permission_mode_and_current_draft(self):
        with Api(None) as api, Tty(api, "-s", "workspace-write", "-a", "on-request") as ui:
            ui.expect("开始编程对话")
            ui.send("窄屏草稿")
            ui.expect("窄屏草稿")
            for width, height in ((38, 36), (64, 9), (28, 18), (108, 26)):
                ui.cursor = len(ui.raw)
                ui.size(width, height)
                ui.expect("工作区写入 · on-request")
                ui.expect("窄屏草稿")
            ui.send("\x15")
            ui.exit()
            self.assertFalse(api.requests)

    def test_unicode_paste_resize_search_and_resume_picker(self):
        with Api(reply) as api:
            with Tty(api,"--no-subagents") as ui:
                ui.expect("\x1b[?1049h")
                ui.expect("开始编程对话")
                ui.send("/")
                ui.expect("查看命令与快捷键")
                ui.send("\x15")
                ui.send("\x1b[200~中文🔬\r\n第二行\x1b[20")
                time.sleep(.05)
                ui.send("1~")
                ui.expect("第二行")
                self.assertEqual(len(api.requests),0)
                ui.send("\x1b[D\x7f三\x1b[F\r")
                ui.expect("中文回答1")
                self.assertEqual(users(api.requests[0])[-1],"中文🔬\n第三行")
                ui.size(44,13)
                ui.expect("CordiAct")
                ui.send("\x12")
                ui.expect("搜索输入历史")
                ui.send("第三行\r\r")
                ui.expect("中文回答2")
                self.assertEqual(users(api.requests[1])[-1],"中文🔬\n第三行")
                ui.idle()
                ui.send("\x1b[Z")
                ui.expect("规划模式")
                ui.exit()
            with Tty(api,"resume") as ui:
                ui.expect("继续会话")
                ui.send("\r")
                ui.expect("中文回答2")
                ui.exit()

    def test_steer_and_queue_have_different_turn_boundaries(self):
        gate=threading.Event()
        def model(req,n):
            if n==1: gate.wait(10)
            return reply(req,n)
        with Api(model) as api, Tty(api) as ui:
            ui.expect("开始编程对话")
            ui.send("first\r")
            ui.expect("补充当前任务")
            try:
                ui.send("steer\r")
                ui.expect("等待发送")
                ui.send("queued\t")
                ui.expect("加入下一轮")
            finally:
                gate.set()
            ui.expect("中文回答3")
            second=api.requests[1]["input"]
            self.assertEqual(users(api.requests[1])[-1],"steer")
            self.assertEqual(users(api.requests[2])[-1],"queued")
            self.assertEqual(len(api.requests),3)
            self.assertTrue(any(m.get("role")=="assistant" for m in second))
            turns=[r["client_metadata"]["turn_id"] for r in api.requests]
            self.assertEqual(turns[0],turns[1])
            self.assertNotEqual(turns[1],turns[2])
            ui.exit()

    def test_only_fresh_confirmation_can_approve(self):
        def model(req,n):
            return sse([patch(PATCH, "edit"+str(n))],n) if n in (1,3) else reply(req,n)
        with Api(model) as api,Tty(api,"-s","read-only","-a","on-request") as ui:
            ui.expect("开始编程对话")
            ui.send("test\ryes\r")
            ui.expect("输入 yes")
            self.assertFalse((api.ws/"note.txt").exists())
            ui.send("\x1b[200~yes\x1b[201~")
            ui.expect("手动输入答复")
            ui.send("\r")
            ui.expect("中文回答2")
            self.assertFalse((api.ws/"note.txt").exists())
            ui.send("\x15try again\r")
            ui.expect("输入 yes")
            ui.send("yes\r")
            ui.expect("中文回答4")
            self.assertEqual((api.ws/"note.txt").read_text().strip(),"Hello")
            ui.exit()

    def test_permission_picker_confirm_cancel_and_restrict(self):
        def model(req,n):
            return sse([patch(PATCH, "edit"+str(n))],n) if n in (1,3) else reply(req,n)
        with Api(model) as api,Tty(api,"-s","read-only","-a","never") as ui:
            ui.expect("开始编程对话")
            ui.send("/permissions\r")
            ui.expect("选择权限档案")
            ui.send(":danger\r")
            ui.expect("命令将脱离沙盒")
            ui.expect("输入 yes 确认切换")
            ui.send("\r")
            ui.expect("已保留原权限")
            ui.send("first\r")
            ui.expect("中文回答2")
            self.assertFalse((api.ws/"note.txt").exists())
            ui.send("/permissions :workspace\r")
            ui.expect("输入 yes 确认切换")
            ui.send("yes\r")
            ui.expect(":workspace")
            ui.send("second\r")
            ui.expect("中文回答4")
            self.assertEqual((api.ws/"note.txt").read_text().strip(), "Hello")
            ui.send("/approve\r")
            ui.expect("选择审批方式")
            ui.send("auto_review\r")
            ui.expect("可自动批准")
            ui.send("yes\r")
            ui.expect("独立审核")
            ui.exit()
        self.assertEqual(len(api.requests),4)

    def test_slash_model_picker_and_cancel(self):
        with Api(reply) as api,Tty(api) as ui:
            ui.expect("开始编程对话")
            ui.send("/model\r")
            ui.expect("选择模型")
            ui.expect("● gpt-5.5")
            ui.send("\x1b")
            ui.expect("描述要完成")
            ui.send("/effort\r")
            ui.expect("选择思考强度")
            ui.send("high\r")
            ui.expect("思考强度 high")
            ui.send("hi\r")
            ui.expect("中文回答1")
            self.assertEqual(api.requests[0]["reasoning"]["effort"],"high")
            ui.exit()

    def test_named_new_clear_usage_and_rollout(self):
        with Api(reply) as api:
            with Tty(api) as ui:
                ui.expect("开始编程对话")
                ui.send("/rollout\r")
                ui.expect("还没有可用的日志")
                ui.send("/new 现场调查\r")
                ui.expect("现场调查")
                ui.idle()
                ui.send("first topic\r")
                ui.expect("中文回答1")
                ui.idle()
                ui.send("/usage\r")
                ui.expect("已用 10 输入")
                ui.send("/rollout\r")
                ui.expect("会话日志")
                ui.expect("rollout-")
                ui.send("/clear next topic\r")
                ui.expect("next topic")
                ui.expect("开始编程对话")
                ui.send("/usage\r")
                ui.expect("已用 0 输入")
                ui.send("independent\r")
                ui.expect("中文回答2")
                ui.exit()
            self.assertNotIn("first topic",users(api.requests[-1]))
            self.assertEqual(len(api.requests),2)
            api.run(BIN,"exec","resume","现场调查","resume first")
            self.assertIn("first topic",users(api.requests[-1]))
            self.assertNotIn("independent",users(api.requests[-1]))
            self.assertIn("next topic",api.run(BIN,"sessions").stdout)

    def test_inline_clear_and_failed_naming_preserves_session(self):
        with Api(reply) as api,Tty(api,"--no-alt-screen","--ephemeral") as ui:
            ui.expect("› ")
            ui.send("keep me\r")
            ui.expect("中文回答1")
            ui.expect("› ")
            ui.send("/clear cannot save\r")
            ui.expect("ephemeral threads")
            ui.expect("› ")
            ui.send("retained\r")
            ui.expect("中文回答2")
            ui.expect("› ")
            ui.send("/clear\r")
            ui.expect("\x1b[3J\x1b[2J\x1b[H")
            ui.expect("› ")
            ui.send("new conversation\r")
            ui.expect("中文回答3")
            ui.expect("› ")
            ui.send("/exit\r")
            self.assertEqual(ui.proc.wait(timeout=8),0)
            self.assertIn("keep me",users(api.requests[1]))
            self.assertNotIn("keep me",users(api.requests[2]))
            self.assertFalse(list((api.codex/"sessions").rglob("*.jsonl")))

    def test_backtrack_rename_and_archive(self):
        with Api(reply) as api:
            with Tty(api) as ui:
                ui.expect("开始编程对话")
                ui.send("original task\r")
                ui.expect("中文回答1")
                ui.send("wrong approach\r")
                ui.expect("中文回答2")
                # The streamed message can arrive a frame before turn/completed.
                # Esc is deliberately bound to interrupt while still streaming.
                ui.size(93,24)
                ui.expect("Esc Esc 回退")
                ui.send("\x1b\x1b")
                ui.expect("回退到所选消息之前")
                ui.send("\r")
                ui.expect("已回退对话")
                ui.send("\x15replacement\r")
                ui.expect("中文回答3")
                self.assertNotIn("wrong approach",users(api.requests[-1]))
                self.assertIn("original task",users(api.requests[-1]))
                self.assertEqual(users(api.requests[-1])[-1],"replacement")
                ui.send("/rename project notes\r")
                ui.expect("会话名  project notes")
                ui.send("/archive\r")
                ui.expect("已归档")
                ui.exit()
            self.assertNotIn("project notes",api.run(BIN,"sessions").stdout)
            self.assertIn("project notes",api.run(BIN,"sessions","--archived").stdout)
            api.run(BIN,"unarchive","--last")
            api.run(BIN,"exec","resume","project notes","continue")
            self.assertIn("replacement",users(api.requests[-1]))
            self.assertNotIn("wrong approach",users(api.requests[-1]))

    def test_file_mention_does_not_send_or_attach_contents(self):
        with Api(reply) as api:
            (api.ws/"src").mkdir()
            (api.ws/"src/中文文件.ts").write_text("must-not-upload-the-file")
            with Tty(api) as ui:
                ui.expect("开始编程对话")
                ui.send("看看 @中文")
                ui.expect("选择文件")
                ui.expect("src/中文文件.ts")
                ui.send("\t")
                ui.expect("看看 src/中文文件.ts")
                self.assertEqual(len(api.requests),0)
                ui.send("的改动\r")
                ui.expect("中文回答1")
                ui.expect("默认模式")
                self.assertEqual(users(api.requests[0])[-1],"看看 src/中文文件.ts 的改动")
                self.assertNotIn("must-not-upload-the-file",str(api.requests[0]))
                ui.send("second @中文")
                ui.expect("选择文件")
                ui.send("\x1b")
                ui.expect("Ctrl+D 退出")
                ui.send("\r")
                ui.expect("中文回答2")
                ui.expect("默认模式")
                self.assertEqual(users(api.requests[1])[-1],"second @中文")
                ui.exit()

    def test_review_isolated_from_chat(self):
        with Api(reply) as api,Tty(api) as ui:
            ui.expect("开始编程对话")
            ui.send("/review check the config\r")
            ui.expect("中文回答1")
            self.assertEqual(api.requests[0]["client_metadata"]["x-openai-subagent"],"review")
            self.assertEqual(users(api.requests[0])[-1],"check the config")
            ui.send("follow up\r")
            ui.expect("中文回答2")
            self.assertNotIn("x-openai-subagent",api.requests[1]["client_metadata"])
            self.assertIn("<action>review</action>", "".join(users(api.requests[1])))
            ui.exit()

    def test_diff_pager_resize_navigation_and_close(self):
        with Api(reply) as api:
            (api.ws/"base.txt").write_text("line 1\n")
            subprocess.run(["git","add","base.txt"],cwd=api.ws,env=api.env,check=True)
            (api.ws/"base.txt").write_text("line 2\n")
            (api.ws/"文件 tag.txt").write_text("hi\n"+"\n".join("more "+str(i) for i in range(30))+"\nend\n")
            with Tty(api) as ui:
                ui.expect("开始编程对话")
                ui.send("/diff\r")
                ui.expect("工作区差异")
                ui.expect("已暂存")
                ui.expect("未暂存与未跟踪")
                ui.send("n")
                ui.expect("文件 tag.txt")
                ui.size(65,14)
                # Contiguous navigation keys can arrive in one PTY read.
                ui.send("nG")
                ui.expect("+end")
                ui.send("g")
                ui.expect("已暂存")
                ui.send("\x1b")
                ui.expect("默认模式")
                ui.exit()
            self.assertFalse(api.requests)

    def test_inline_diff_from_subdir_is_local_and_ignores_filters(self):
        with Api(reply) as api:
            sub=api.ws/"sub"
            sub.mkdir()
            (api.ws/"test.txt").write_text("before\n")
            (api.ws/".gitignore").write_text("excluded\n")
            (api.ws/"excluded").write_text("ignored-marker\n")
            def git(*args):
                subprocess.run(["git",*args],cwd=api.ws,env=api.env,check=True)
            git("add","test.txt",".gitignore")
            git("config","filter.normalize.clean","sed s/ORIGINAL/FILTERED/g")
            (api.ws/".gitattributes").write_text("*.txt filter=normalize\n")
            (api.ws/"test.txt").write_text("ORIGINAL\n")
            (api.ws/"-name with space.txt").write_text("untracked-marker\n")
            with Tty(api,"--no-alt-screen","-C",str(sub)) as ui:
                ui.expect("›")
                ui.send("/diff\r")
                ui.expect("已暂存")
                ui.expect("+ORIGINAL")
                ui.expect("untracked-marker")
                ui.expect("›")
                self.assertNotIn(b"ignored-marker",ui.raw)
                self.assertNotIn(b"FILTERED",ui.raw)
                ui.send("/exit\r")
                self.assertEqual(ui.proc.wait(timeout=8),0)
            self.assertFalse(api.requests)

    def test_init_uses_the_release_prompt_and_normal_tool_approval(self):
        prompt = (ROOT / ".upstream/codex-rs/tui/assets/prompt_for_init_command.md").read_text()
        def model(req, n):
            if n == 1:
                return sse([patch(PATCH.replace("note.txt","AGENTS.md"))], n)
            return reply(req,n)
        with Api(model) as api, Tty(api, "-s","workspace-write","-a","never") as ui:
            ui.expect("开始编程对话")
            ui.send("/init\r")
            ui.expect("中文回答2")
            self.assertEqual(users(api.requests[0])[-1],prompt)
            self.assertEqual((api.ws/"AGENTS.md").read_text().strip(),"Hello")
            ui.exit()

    def test_list_and_stop_background_terminals_do_not_prompt_model(self):
        def model(req, n):
            if n == 1:
                return sse([function("exec_command","job",cmd="sleep 45",yield_time_ms=100)], n)
            return reply(req,n)
        with Api(model) as api,Tty(api) as ui:
            ui.expect("开始编程对话")
            ui.send("start\r")
            ui.expect("中文回答2")
            ui.idle()
            ui.send("/ps\r")
            ui.expect("#1  sleep 45")
            ui.send("/stop\r")
            ui.expect("已停止当前会话的后台终端")
            ui.send("/ps\r")
            ui.expect("没有运行中的后台终端")
            self.assertEqual(len(api.requests),2)
            ui.exit()

    def test_copy_choices_and_ephemeral_markdown_clipboard(self):
        code = "const answer = 42;"
        value = "示例\n" + chr(96)*3 + "ts\n" + code + "\n" + chr(96)*3
        def model(_, n):
            return sse([message(value)], n)
        def clipboard(text):
            return "\x1b]52;c;" + base64.b64encode(text.encode()).decode() + "\x07"
        with Api(model) as api,Tty(api,"--ephemeral") as ui:
            ui.expect("开始编程对话")
            ui.send("test\r")
            ui.expect(code)
            ui.idle()
            ui.send("/copy\r")
            ui.expect("选择要复制的内容")
            ui.send("2\r")
            ui.expect(clipboard(code))
            ui.expect("已发送剪贴板请求")
            ui.send("/export\r")
            ui.expect("导出会话为 Markdown")
            ui.send("1\r")
            ui.expect(clipboard("# Codex conversation\n\n## User\n\ntest\n\n## Assistant\n\n"+value+"\n"))
            ui.exit()
            self.assertEqual(len(api.requests),1)
            self.assertFalse(list(api.codex.rglob("rollout-*.jsonl")))

    def test_file_export_after_resume_and_compaction_checks_conflicts(self):
        target="export  notes.md"
        def model(req,n):
            if n==1:
                return sse([function("exec_command","cmd",cmd="printf visible-output")],n)
            return reply(req,n)
        with Api(model) as api:
            api.run(BIN,"exec","first request")
            with Tty(api,"resume","--last","--include-non-interactive") as ui:
                ui.expect("中文回答2")
                ui.send("/compact\r")
                ui.expect("上下文已压缩")
                ui.send("next request\r")
                ui.expect("中文回答4")
                ui.idle()
                ui.send("/export "+target+"\r")
                ui.expect("已保存会话到")
                path=api.ws/target
                exported=path.read_text()
                self.assertIn("## User\n\nfirst request",exported)
                self.assertIn("## Assistant\n\n中文回答4",exported)
                self.assertIn("## Activity\n\n    $ ",exported)
                self.assertIn("\n    visible-output",exported)
                self.assertNotIn("中文回答3",exported)
                self.assertEqual(path.stat().st_mode & 0o777,0o600)
                path.write_text("keep me")
                ui.send("/export "+target+"\r")
                ui.expect("输入 yes 确认替换")
                ui.send("\r")
                ui.expect("已保留原文件")
                self.assertEqual(path.read_text(),"keep me")
                ui.send("/export "+target+"\r")
                ui.expect("输入 yes 确认替换")
                path.write_text("changed after prompt")
                ui.send("yes\r")
                ui.expect("export destination changed")
                self.assertEqual(path.read_text(),"changed after prompt")
                ui.send("/export "+target+"\r")
                ui.expect("输入 yes 确认替换")
                ui.send("yes\r")
                ui.expect("已保存会话到")
                self.assertEqual(path.read_text(),exported)
                ui.exit()
                self.assertEqual(len(api.requests),4)

    def test_no_alt_screen(self):
        with Api(reply) as api,Tty(api,"--no-alt-screen") as ui:
            ui.expect("›")
            ui.send("/exit\r")
            self.assertEqual(ui.proc.wait(timeout=8),0)
            self.assertNotIn(b"\x1b[?1049h",ui.raw)


if __name__=="__main__":
    unittest.main(verbosity=2)
