"""Compare command I/O on real processes, without a provider or model."""
import base64
import unittest
from app_server import Editor
from parity import BIN, REFERENCE
from responses import Api

SHELL = ["/bin/bash", "-c"]


def probe(binary):
    with Api(None) as api:
        result = api.run(binary, "sandbox", "-P", ":read-only", "--", *SHELL,
                         "cat; printf error >&2; exit 11", input="hello\n", check=False)
        assert result.stderr.endswith("error"), result.stderr[-270:]
        with Editor(api, binary) as e:
            e.initialize()
            answer = e.call("command/exec", command=[*SHELL, 'printf "$FOO"; printf mid >&2; exit 7'],
                            env={"FOO":"value"}, cwd=str(api.ws),
                            sandboxPolicy={"type":"readOnly","networkAccess":False})
            return result.stdout, result.returncode, answer


def collected(editor, channel="stdout"):
    return b"".join(base64.b64decode(frame["params"]["deltaBase64"], validate=True)
                    for frame in editor.frames if frame.get("method") == "command/exec/outputDelta"
                    and frame["params"]["stream"] == channel)


class LocalCommands(unittest.TestCase):
    def test_reference(self):
        result = probe(BIN)
        self.assertEqual(result, ("hello\n", 11, {"exitCode":7,"stdout":"value","stderr":"mid"}))
        self.assertEqual(result, probe(REFERENCE))

    def test_cli_forwards_final_chunk_and_waits_for_pipe_capacity(self):
        with Api(None) as api:
            # More than 128 input chunks. The child only starts reading once
            # the forwarding pipeline has had time to fill its bounded queue.
            payload = "xyz123\n" * 1_500_000
            result = api.run(BIN, "sandbox", "-P", ":read-only", "--", *SHELL,
                             "sleep 1; wc -c", input=payload, timeout=30)
            self.assertEqual(int(result.stdout), len(payload))
            for data in ("", "a", "末尾没有换行", "a" * 8193, "\0" * 4096):
                result = api.run(BIN, "sandbox", "--", "cat", input=data, timeout=10)
                self.assertEqual(result.stdout, data)

    def test_sandbox_access(self):
        with Api(None) as api:
            p = api.run(BIN, "sandbox", "-P", ":read-only", "--", *SHELL, "printf nope > a", check=False)
            self.assertNotEqual(p.returncode, 0)
            self.assertFalse((api.ws/"a").exists())
            api.run(BIN, "sandbox", "-P", ":workspace", "--", *SHELL, "printf ok > b")
            self.assertEqual((api.ws/"b").read_text(), "ok")
            self.assertEqual(api.requests, [])

    def test_streamed_pipe_and_eof(self):
        with Api(None) as api, Editor(api) as editor:
            editor.initialize()
            rid = editor.begin("command/exec", processId="pipe", command=[*SHELL,"cat; printf done >&2"],
                               streamStdin=True, streamStdoutStderr=True)
            editor.call("command/exec", processId="pipe", command=["pwd"], expected_error=-32602)
            editor.call("command/exec/resize", processId="pipe", size={"rows":24,"cols":96}, expected_error=-32602)
            data = bytes(range(256))
            editor.call("command/exec/write", processId="pipe",
                        deltaBase64=base64.b64encode(data).decode(), closeStdin=True)
            self.assertEqual(editor.wait(reply=rid)["result"], {"exitCode":0,"stdout":"","stderr":""})
            self.assertEqual(collected(editor), data)
            self.assertEqual(collected(editor, "stderr"), b"done")
            editor.call("command/exec/terminate", processId="pipe", expected_error=-32602)

    def test_pty_resize_and_terminate(self):
        with Api(None) as api, Editor(api) as e:
            e.initialize()
            rid = e.begin("command/exec", processId="pty", command=[*SHELL, "printf ready; read x; stty size; sleep 60"],
                          tty=True, size={"rows":24,"cols":80})
            e.wait("command/exec/outputDelta")
            e.call("command/exec/resize", processId="pty", size={"rows":40,"cols":120})
            e.call("command/exec/write", processId="pty", deltaBase64="eAo=")
            while b"40 120" not in collected(e):
                e.wait("command/exec/outputDelta")
            e.call("command/exec/terminate", processId="pty")
            self.assertNotEqual(e.wait(reply=rid)["result"]["exitCode"], 0)

    def test_deadline_and_limits(self):
        with Api(None) as api, Editor(api) as e:
            e.initialize()
            e.call("command/exec", command=[], expected_error=-32602)
            e.call("command/exec", command=["pwd"], timeoutMs=30, disableTimeout=True, expected_error=-32602)
            self.assertEqual(e.call("command/exec", command=["sleep","10"], timeoutMs=150)["exitCode"],124)
            result=e.call("command/exec", command=[*SHELL,"printf abcde; printf 012345 >&2"],outputBytesCap=3)
            self.assertEqual(result,{"exitCode":0,"stdout":"abc","stderr":"012"})
            e.call("command/exec", processId="limited", command=["printf","1234567"],
                   outputBytesCap=4,streamStdoutStderr=True)
            self.assertEqual(collected(e),b"1234")
            self.assertTrue(any(f.get("params",{}).get("capReached") for f in e.frames))

    def test_command_permissions(self):
        with Api(None) as api, Editor(api) as e:
            e.initialize()
            p = e.call("command/exec", command=[*SHELL, "printf no > bad"], permissionProfile=":read-only")
            self.assertNotEqual(p["exitCode"],0)
            self.assertFalse((api.ws/"bad").exists())
            p = e.call("command/exec", command=[*SHELL, "printf ok > out"], sandboxPolicy={
                "type":"workspaceWrite","writableRoots":[],"networkAccess":False,
                "excludeTmpdirEnvVar":True,"excludeSlashTmp":True})
            self.assertEqual(p["exitCode"],0)
            self.assertEqual((api.ws/"out").read_text(),"ok")


if __name__ == "__main__":
    unittest.main(verbosity=2)
