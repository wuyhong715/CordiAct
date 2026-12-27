#!/usr/bin/env python3
"""Fetch version-matched test executables and the separate bubblewrap utility."""
import argparse
import platform
import subprocess
import tempfile
from pathlib import Path
from upstream import LOCK, sha


def fetch(program, directory, machine):
    asset = f"{program}-{machine}-unknown-linux-musl.zst"
    digest = LOCK["oracles"][asset]
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        archive = Path(tmp) / asset
        url = LOCK["release"].replace("/tag/", "/download/") + "/" + asset
        subprocess.run(["curl", "--proto", "=https", "--fail", "--silent", "--show-error",
                        "--location", "--retry", "4", "--retry-all-errors",
                        "--max-time", "300", url, "-o", archive], check=True)
        if "sha256:" + sha(archive) != digest:
            raise SystemExit("Invalid checksum for " + asset)
        out = Path(tmp) / program
        subprocess.run(["zstd", "-q", "-d", archive, "-o", out], check=True)
        out.chmod(0o755)
        out.replace(directory / program)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--sandbox-only", action="store_true")
    args = parser.parse_args()
    args.directory.mkdir(parents=True, exist_ok=True)
    for executable in (["bwrap"] if args.sandbox_only else
                       ["bwrap", "codex", "codex-code-mode-host", "codex-exec-server"]):
        fetch(executable, args.directory, platform.machine())
    print(sha(args.directory / "bwrap"))
