#!/usr/bin/env python3
"""Materialize and audit one immutable upstream source tree. Never run upstream setup scripts."""
from pathlib import Path
import argparse
import hashlib
import json
import os
import subprocess
import shutil
import tarfile
import tempfile
import tomllib

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / ".upstream"
META = ROOT / "upstream" / "codex"
LOCK = json.loads((META / "release.json").read_text())


def sha(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f,'sha256').hexdigest()


def fingerprint(root):
    """Hash sorted names, kind, bytes, and executable bit independently of tar headers."""
    tree = hashlib.sha256()
    for path in sorted(root.rglob("*")):
        if path.is_symlink():
            if not path.resolve().is_relative_to(root.resolve()):
                raise ValueError("external symlink")
            mode, data = "120000", os.readlink(path)
        elif path.is_file():
            mode, data = ("100755" if path.stat().st_mode & 0o111 else "100644"), sha(path)
        elif path.is_dir():
            continue
        else:
            raise ValueError("unexpected archive member")
        tree.update(f'{mode}\0{path.relative_to(root).as_posix()}\0{data}\n'.encode())
    return tree.hexdigest()


def verify(root):
    if root.is_symlink() or fingerprint(root) != LOCK["treeSha256"]:
        raise SystemExit("Upstream source differs from release.json. Check local changes in .upstream.")
    package = tomllib.loads((root/"codex-rs/Cargo.toml").read_text())["workspace"]["package"]
    if package["version"] != LOCK["version"] or LOCK['tag'] != 'rust-v' + package['version']:
        raise SystemExit("Mismatched release version")
    for name in ("LICENSE", "NOTICE"):
        if (root/name).read_bytes() != (META/name).read_bytes():
            raise SystemExit("Update the original license and notices")
    for path, digest in LOCK['referenceFiles'].items():
        if sha(root/"codex-rs"/path) != digest:
            raise SystemExit(f"Unexpected upstream file {path}")
    print(f"OpenAI Codex {LOCK['tag']} at {LOCK['commit']} verified")


def obtain(archive):
    with tempfile.TemporaryDirectory(dir=ROOT) as tmp:
        tmp = Path(tmp)
        if archive is None:
            archive = tmp / "source.tar.gz"
            subprocess.run(["curl", "--fail", "--location", "--silent", "--show-error",
                            "--proto", "=https", "--retry", "4", "--max-time", "300",
                            LOCK["archive"], "-o", archive], check=True)
        if sha(archive) != LOCK["archiveSha256"]:
            raise SystemExit("Unexpected Codex archive checksum")
        staged = tmp / "unpack"
        # Python 3.11.2 lacks tarfile's data filter. Extract regular files
        # first, then install only relative links pointing to verified files.
        links = []
        with tarfile.open(archive, 'r:gz') as tar:
            for entry in tar:
                name = Path(entry.name)
                if name.is_absolute() or ".." in name.parts or not name.parts:
                    raise ValueError("unsafe archive path")
                output = staged / name
                if entry.isdir():
                    output.mkdir(parents=True, exist_ok=True)
                elif entry.isfile():
                    output.parent.mkdir(parents=True, exist_ok=True)
                    with tar.extractfile(entry) as stream, output.open("xb") as dest:
                        shutil.copyfileobj(stream, dest)
                    output.chmod(0o755 if entry.mode & 0o111 else 0o644)
                elif entry.issym() and not os.path.isabs(entry.linkname):
                    links.append((output, entry.linkname))
                else:
                    raise ValueError("unsupported archive member")
        for output, rel in links:
            target = (output.parent / rel).resolve()
            if not target.is_relative_to(staged) or not target.is_file():
                raise ValueError("unsafe source link")
            output.symlink_to(rel)
        source = staged / ("codex-" + LOCK["commit"])
        verify(source)
        source.rename(SOURCE)


def audit():
    """Assert the linked feature closure, including transitive dependencies."""
    deps = tomllib.loads((ROOT / "Cargo.lock").read_text())["package"]
    upstream = {entry["name"] for entry in deps if entry["name"].startswith("codex-") and not entry.get("source")}
    forbidden = {"codex-core", "codex-cli", "codex-tui", "codex-exec", "codex-app-server",
                 "codex-app-server-client", "codex-guardian-v2", "codex-guardian-v3"}
    required = {"codex-arg0", "codex-apply-patch", "codex-linux-sandbox", "codex-sandboxing",
                "codex-api", "codex-login", "codex-protocol", "codex-exec-server"}
    if not required <= upstream or upstream & forbidden:
        raise SystemExit(f"Invalid Rust boundary: {sorted((required-upstream)|(upstream & forbidden))}")
    # Newer Codex alpha workspaces deliberately publish internal crates as
    # version 0.0.0 while the release itself remains semver-addressed. They
    # are still pinned by the immutable source tree and are not external
    # dependencies.
    allowed_versions = {LOCK["version"]}
    if LOCK["version"].endswith("-alpha.32"):
        allowed_versions.add("0.0.0")
    if any(dep["version"] not in allowed_versions for dep in deps if dep["name"] in upstream):
        raise SystemExit("Codex dependency is outside the selected release")
    print(f"{len(upstream)} system dependencies. No upstream Rust agent, CLI, app server or TUI.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--archive", type=Path, help="Use a previously downloaded release tarball")
    parser.add_argument("--check", action="store_true", help="Offline audit only")
    options = parser.parse_args()
    if SOURCE.exists() or options.check:
        verify(SOURCE)
    else:
        obtain(options.archive)
    audit()
