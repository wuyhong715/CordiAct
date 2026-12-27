"""Targeted offline smoke test on a snapshot of CordiHost's verified Debian guest.

Use trusted artifacts from the two repositories. QEMU has no NIC and no host
directory mounts. Only the synthetic Android status endpoint answers the CLI.
"""
import argparse
import base64
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import select
import shutil
import signal
import struct
import subprocess
import tempfile
import time
from types import SimpleNamespace
import zipfile

from guest_bridge import Android

# wuyhong715/CordiHost 327a9223, Actions 52093597008, artifact 17969906266.
IMAGE = "e969f1175d05c25234d9192f13144b7bde3152e96cef61c7a2027d3cb99ba69b"
MEMORY = 1024
TESTS = Path(__file__).resolve().parent


def verify(path, expected):
    with path.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != expected:
            raise ValueError("wrong SHA-256: " + path.name)


def disk(source, dest, spec):
    """Expand the RAW/DONT_CARE Android sparse-v1 subset from guest/sparse.py."""
    header = struct.Struct("<IHHHHIIII")
    chunk = struct.Struct("<HHII")
    magic, major, minor, hs, cs, block, count, segments, _ = header.unpack(source.read(header.size))
    assert (magic, major, minor, hs, cs) == (0xed26ff3a, 1, 0, header.size, chunk.size)
    assert block == 65536 and count * block == spec["length"]
    checksum = hashlib.sha256()
    zeros = bytes(1024 * 1024)
    for _ in range(segments):
        kind, _, blocks, total = chunk.unpack(source.read(cs))
        size = blocks * block
        assert kind in (0xcac1, 0xcac3) and dest.tell() + size <= spec["length"]
        assert total == cs + (size if kind == 0xcac1 else 0)
        while size:
            n = min(len(zeros), size)
            if kind == 0xcac1:
                data = source.read(n)
                assert len(data) == n
                dest.write(data)
            else:
                data = zeros[:n]
                dest.seek(n, os.SEEK_CUR)
            checksum.update(data)
            size -= n
    assert not source.read(1) and dest.tell() == spec["length"]
    dest.truncate()
    assert checksum.hexdigest() == spec["sha256"]


def unpack(path, directory):
    verify(path, IMAGE)
    with zipfile.ZipFile(path) as bundle:
        manifest = json.loads(bundle.read("manifest.json"))
        assert manifest["format"] == 2
        for name in ("kernel", "initrd", "root.img"):
            spec = manifest["files"][name]
            target = directory / name
            with bundle.open(name + ".chz") as member, gzip.open(member) as src, target.open("xb") as dest:
                if name == "root.img":
                    assert spec["encoding"] == "android-sparse-v1"
                    disk(src, dest, spec)
                else:
                    shutil.copyfileobj(src, dest)
            if name != "root.img":
                verify(target, spec["sha256"])
            target.chmod(0o400)
    return manifest


def printable(output):
    # Strip the PTY's bracketed-paste markers, CRLF and other terminal controls.
    text = re.sub(rb"\x1b\[[0-?]*[ -/]*[@-~]", b"", output).decode(errors="replace")
    return "".join(c for c in text if c.isprintable() or c in "\n\t").strip()


class Console:
    def __init__(self, proc):
        self.proc = proc
        self.queue = bytearray()
        self.serial = 0
        self.peer = SimpleNamespace(server=SimpleNamespace(calls=[], memory=MEMORY))

    def send(self, kind, data=b""):
        self.proc.stdin.write(b"CH1 " + kind + b" " + base64.b64encode(data) + b"\n")
        self.proc.stdin.flush()

    def receive(self, expected, until):
        while True:
            while b"\n" not in self.queue:
                remaining = until - time.monotonic()
                if remaining <= 0 or not select.select([self.proc.stdout], [], [], remaining)[0]:
                    raise TimeoutError(expected)
                data = os.read(self.proc.stdout.fileno(), 65536)
                if not data:
                    raise EOFError(expected)
                self.queue.extend(data)
            line, _, self.queue = self.queue.partition(b"\n")
            if not line.startswith(b"CH1 "):
                continue
            kind, _, payload = line[4:].partition(b" ")
            data = base64.b64decode(payload)
            if kind in (b"ERROR", b"FERR", b"WARNING"):
                raise ValueError(kind, data[:512])
            if kind == b"ACALL":
                assert data[4:5] == b"J"
                response = Android.reply(self.peer, json.loads(data[5:]))
                self.send(b"AREPLY", data[:4] + response)
            if kind == expected:
                return data

    def run(self, command, timeout=360, report=False):
        self.send(b"IN", command.encode() + b""" ; printf '\\036EXIT=%d\\037\\n' "$?"\r""")
        output = bytearray()
        sent = 0
        deadline = time.monotonic() + timeout
        try:
            while True:
                output.extend(self.receive(b"OUT", deadline))
                end = re.search(rb"\x1eEXIT=(\d+)\x1f", output)
                if report:
                    stop = end.start() if end else output.rfind(b"\n") + 1
                    if stop > sent:
                        line = printable(output[sent:stop])
                        if line:
                            print(line, flush=True)
                        sent = stop
                if end:
                    assert int(end[1]) == 0, command
                    return printable(output[:end.start()])
        except Exception:
            print(printable(output[-2500:]), flush=True)
            raise

    def transfer(self, path, name, expected):
        def part(kind, content):
            self.serial += 1
            nonce = self.serial.to_bytes(4, "big")
            self.send(kind, nonce + content)
            assert self.receive(b"FOK", time.monotonic() + 90) == nonce
        part(b"FPUT", name.encode())
        with path.open("rb") as src:
            while data := src.read(48 * 1024):
                part(b"FWRITE", data)
        part(b"FSAVE", bytes.fromhex(expected))

    def exercise(self, bundle, digest, driver):
        deadline = time.monotonic() + 360
        caps = self.receive(b"CAPS", deadline).split()
        assert {b"share-v2", b"agent-v1"} <= set(caps)
        assert self.receive(b"HELLO", deadline) == b"debian-13 arm64 v1"
        self.send(b"SIZE", b"106 34")
        self.run("stty -echo; PS1=''")
        system = self.run("id -un && uname -mr && getconf GNU_LIBC_VERSION && python3 -V && command -v cordi")
        print(system, flush=True)
        assert "cordi" in system and "aarch64" in system and "/usr/local/bin/cordi" in system
        print("Sending ARM64 bundle and test driver over share-v2", flush=True)
        self.transfer(bundle, "CordiAct.zip", digest)
        self.transfer(driver, "check.zip", hashlib.sha256(driver.read_bytes()).hexdigest())
        assert digest in self.run("cd ~/Share && sha256sum CordiAct.zip")
        print("CordiHost share-v2 transfer verified", flush=True)
        self.run("python3 -m zipfile -e CordiAct.zip bundle && cd bundle && sha256sum -c SHA256SUMS"
                 " && python3 install.py --check && python3 install.py", timeout=600, report=True)
        print("Checking sandbox, coding task, resume and MCP", flush=True)
        result = self.run("cd ~/Share && python3 -m zipfile -e check.zip suite && cd suite"
                          " && export CORDIACT_BIN=$HOME/.local/bin CORDIACT_DISPOSABLE_VM=1"
                          " CORDIACT_NODE=$HOME/.local/opt/cordiact/current/lib/cordiact/node"
                          " && python3 -u guest_session.py", timeout=900, report=True)
        assert "red/green coding turn and cold resume passed" in result
        assert "manual approval and cordi mcp passed" in result
        assert [v["name"] for v in self.peer.server.calls] == ["android_status"]
        self.run("cd ~/Share/bundle && python3 install.py --remove && test ! -L ~/.local/bin/cordiact")
        print("Uninstall verified", flush=True)
        self.send(b"STOP")
        self.receive(b"BYE", time.monotonic() + 60)
        assert self.proc.wait(timeout=90) == 0


def main():
    if not __debug__:
        raise SystemExit("run without Python optimization flags")
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("guest", type=Path)
    parser.add_argument("package", type=Path)
    parser.add_argument("sha256", help="trusted hash of the ARM64 package ZIP")
    parser.add_argument("--qemu", default="qemu-system-aarch64")
    parser.add_argument("--disk-dir", type=Path, help="scratch directory for the sparse base image")
    args = parser.parse_args()
    verify(args.package, args.sha256)
    with zipfile.ZipFile(args.package) as archive:
        info = json.loads(archive.read("manifest.json"))
        assert info["machine"] == "aarch64"
        print("CordiAct", info["version"], info["commit"], args.sha256, flush=True)
        print("ARM64 QEMU TCG, 2 vCPU,", MEMORY, "MiB, no NIC or host directory mounts", flush=True)
    with tempfile.TemporaryDirectory(dir=args.disk_dir) as base, tempfile.TemporaryDirectory() as tmp:
        directory = Path(base).resolve()
        manifest = unpack(args.guest, directory)
        print("CordiHost kernel", manifest["kernelVersion"], "image verified", IMAGE, flush=True)
        driver = Path(tmp) / "check.zip"
        with zipfile.ZipFile(driver, "w", zipfile.ZIP_DEFLATED) as suite:
            for name in ["responses", "parity", "tui", "install", "guest_session"]:
                suite.write(TESTS / (name + ".py"), name + ".py")
        command = [
            args.qemu, "-machine", "virt", "-cpu", "max", "-m", str(MEMORY),
            "-accel", "tcg,thread=multi,tb-size=48", "-smp", "2",
            "-nodefaults", "-display", "none", "-no-reboot", "-snapshot", "-nic", "none",
            "-kernel", str(directory / "kernel"), "-initrd", str(directory / "initrd"),
            "-append", manifest["params"], "-drive", f"file={directory}/root.img,if=none,format=raw,id=root",
            "-device", "virtio-blk-pci,drive=root", "-device", "virtio-serial-pci",
            "-chardev", "stdio,id=console,signal=off", "-device", "virtconsole,chardev=console",
        ]
        env = dict(PATH=os.environ["PATH"], HOME=tmp, TMPDIR=tmp, LANG="C.UTF-8")
        with subprocess.Popen(command, env=env, stdin=subprocess.PIPE, stdout=subprocess.PIPE) as proc:
            try:
                Console(proc).exercise(args.package, args.sha256, driver)
            finally:
                if proc.poll() is None:
                    proc.kill()
    print("Snapshot removed, offline CordiHost VM check passed")


def interrupted(signum, _frame):
    # A cancelled job still needs to close QEMU and remove the sparse image.
    raise SystemExit(f"Guest verification interrupted by signal {signum}")


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupted)
    main()
