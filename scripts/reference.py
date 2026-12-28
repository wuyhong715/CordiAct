#!/usr/bin/env python3
"""Fetch version-matched test executables and the separate bubblewrap utility."""
import argparse
import json
import platform
import subprocess
import tempfile
from pathlib import Path
from urllib.request import Request, urlopen
from upstream import LOCK, sha


def api_asset_url(asset):
    endpoint = (
        "https://api.github.com/repos/"
        + LOCK["project"]
        + "/releases/tags/"
        + LOCK["tag"]
    )
    request = Request(
        endpoint,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": "cordiact-reference-fetch",
        },
    )
    with urlopen(request, timeout=30) as response:
        release = json.load(response)
    for candidate in release.get("assets", []):
        if candidate.get("name") == asset:
            return (
                "https://api.github.com/repos/"
                + LOCK["project"]
                + "/releases/assets/"
                + str(candidate["id"])
            )
    raise SystemExit("Release asset is missing: " + asset)

def fetch(program, directory, machine):
    asset = f"{program}-{machine}-unknown-linux-musl.zst"
    digest = LOCK["oracles"][asset]
    with tempfile.TemporaryDirectory(dir=directory) as tmp:
        archive = Path(tmp) / asset
        # Include the locked digest in the query so a runner cannot receive a
        # stale architecture-specific CDN object after a release asset was
        # replaced. GitHub preserves the query through the download redirect.
        url = (
            LOCK["release"].replace("/tag/", "/download/")
            + "/"
            + asset
            + "?sha256="
            + digest.removeprefix("sha256:")
        )
        curl = [
            "curl",
            "--proto",
            "=https",
            "--fail",
            "--silent",
            "--show-error",
            "--location",
            "--retry",
            "4",
            "--retry-all-errors",
            "--max-time",
            "300",
        ]
        subprocess.run([*curl, url, "-o", archive], check=True)
        if "sha256:" + sha(archive) != digest:
            # Some ARM runners can receive a stale release-assets CDN object.
            # The REST asset endpoint resolves the canonical object directly.
            subprocess.run(
                [
                    *curl,
                    "--header",
                    "Accept: application/octet-stream",
                    api_asset_url(asset),
                    "-o",
                    archive,
                ],
                check=True,
            )
        actual = "sha256:" + sha(archive)
        if actual != digest:
            raise SystemExit(
                f"Invalid checksum for {asset}: expected {digest}, got {actual}"
            )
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
