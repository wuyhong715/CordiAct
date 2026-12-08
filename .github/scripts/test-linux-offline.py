"""Verify the offline launcher against the Linux kernel used by CI."""

from pathlib import Path
import socket
import subprocess
import sys
import tempfile

SOURCE = Path(__file__).resolve().parents[2] / "tools/linux-bundle/offline.c"

CHILD = r"""
import ctypes
import errno
import socket

libc = ctypes.CDLL(None, use_errno=True)
assert libc.syscall(ctypes.c_long(-1)) == -1 and ctypes.get_errno() == errno.ENOSYS

def denied(operation):
    try:
        operation()
    except PermissionError as error:
        assert error.errno == errno.EPERM
    else:
        raise AssertionError("Offline socket operation was allowed")

denied(lambda: socket.socket(socket.AF_INET))
denied(lambda: socket.socket(socket.AF_INET6))
denied(lambda: socket.socket(socket.AF_NETLINK, socket.SOCK_RAW))
with socket.socket(socket.AF_UNIX) as local:
    denied(lambda: local.connect("\x00cordiact-offline-test"))
    denied(lambda: local.bind("\x00cordiact-offline-test"))
with socket.socket(socket.AF_UNIX, socket.SOCK_DGRAM) as local:
    denied(lambda: local.sendto(b"blocked", "\x00cordiact-offline-test"))
"""

PARENT = r"""
import errno
import os
import socket
import subprocess
import sys

try:
    os.fstat(int(sys.argv[1]))
except OSError as error:
    assert error.errno == errno.EBADF
else:
    raise AssertionError("Host socket descriptor was inherited")

local, peer = socket.socketpair()
with local, peer:
    local.sendall(b"local")
    assert peer.recv(5) == b"local"

subprocess.run([sys.executable, "-c", sys.argv[2]], check=True, timeout=5)
"""


def check_launcher(launcher):
    with socket.socket() as inherited:
        fd = inherited.fileno()
        subprocess.run(
            [launcher, sys.executable, "-c", PARENT, str(fd), CHILD],
            pass_fds=(fd,),
            check=True,
            timeout=10,
        )
        denial = subprocess.run(
            [launcher, "/bin/true"], stdin=inherited, capture_output=True, timeout=5,
        )
    assert denial.returncode == 125 and b"inherited descriptors" in denial.stderr
    print("Offline policy inherited across exec, and local IPC and descriptor checks passed")


if __name__ == "__main__":
    if len(sys.argv) == 2:
        check_launcher(Path(sys.argv[1]).resolve())
    else:
        with tempfile.TemporaryDirectory(prefix="cordiact-offline-") as scratch:
            binary = Path(scratch) / "offline"
            subprocess.run(
                ["cc", "-std=c11", "-D_GNU_SOURCE", "-Wall", "-Wextra", "-Werror",
                 "-O2", SOURCE, "-o", binary],
                check=True,
            )
            check_launcher(binary)
