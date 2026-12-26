#!/usr/bin/env python3
"""Create self-contained Linux volumes from the release build and official Node tarball."""
from hashlib import sha256
from pathlib import Path
import json
import os
import platform
import shutil
import subprocess
import sys
import tarfile
import tempfile
import tomllib

from install import digest, PROGRAMS
from xkb import LIBRARIES, STAGE

ROOT = Path(__file__).resolve().parents[1]
MACHINE = platform.machine()
NODE = Path(os.environ["CORDIACT_NODE_DIR"]).resolve()
BIN = Path(os.environ.get("CORDIACT_BIN", ROOT / "target/release")).resolve()
OUTPUT = ROOT / "artifacts" / f"linux-{MACHINE}"
SIZE = 30 * 1024 * 1024


def run(*args):
    return subprocess.check_output(args, text=True).strip()


def notices(root):
    dst = root / "share/licenses"
    dst.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(NODE / "LICENSE", dst / "Node.txt")
    packages = json.loads((STAGE / "dependencies.json").read_text())
    packages.append({"name": "node", "version": run(NODE / "bin/node", "-v"),
                     "license": "MIT and bundled third-party notices", "source": "https://nodejs.org"})
    meta = json.loads((ROOT / "dist/agent.meta.json").read_text())
    found = set()
    for source in meta["inputs"]:
        if "node_modules/" not in source:
            continue
        for base in (ROOT / source).parents:
            if not (base / "package.json").is_file():
                continue
            pkg = json.loads((base / "package.json").read_text())
            if not pkg.get("name"):
                continue
            if pkg["name"] in found:
                break
            found.add(pkg["name"])
            packages.append({**{k: pkg[k] for k in ("name", "version", "license")},
                             "source": "https://registry.npmjs.org/" + pkg["name"]})
            shutil.copyfile(base / "LICENSE", dst / ("npm-" + pkg["name"].replace("/", "_") + ".txt"))
            break
    target = MACHINE + "-unknown-linux-gnu"
    cargo = json.loads(run("cargo", "metadata", "--locked", "--format-version=1", "--filter-platform", target))
    for pkg in cargo["packages"]:
        if not pkg["source"]:
            continue
        key = pkg["name"] + "-" + pkg["version"]
        source = "https://crates.io/crates/" + pkg["name"] + "/" + pkg["version"]
        packages.append({"name": pkg["name"], "version": pkg["version"], "license": pkg["license"], "source": source})
        crate = Path(pkg["manifest_path"]).parent
        sources = [p for p in crate.iterdir() if p.is_file() and p.name.upper().startswith(
            ("LICENSE", "LICENCE", "NOTICE", "COPYING", "COPYRIGHT", "UNLICENSE"))]
        for directory in ("licenses", "LICENSES", "third-party-licenses"):
            if (crate / directory).is_dir():
                sources += [p for p in (crate / directory).rglob("*") if p.is_file()]
        if pkg["license_file"]:
            sources.append(crate / pkg["license_file"])
        for path in sorted(set(sources)):
            if path.is_file() and path.resolve().is_relative_to(crate.resolve()):
                out = dst / "rust" / key / path.relative_to(crate)
                out.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, out)
    (dst / "dependencies.json").write_text(json.dumps(packages, indent=2) + "\n")


def build(root):
    def copy(source, target, exe=False):
        dest = root / target
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, dest)
        dest.chmod(0o755 if exe else 0o644)

    for name in PROGRAMS:
        copy(BIN / name, f"bin/{name}", True)
    for package, soname in LIBRARIES.items():
        copy(STAGE / soname, f"lib/cordiact/x11/{soname}")
        copy(STAGE / f"{package}.txt", f"share/licenses/debian/{package}.txt")
    copy(NODE / "bin/node", "lib/cordiact/node", True)
    for file in ["agent.mjs", "catalog.json", "agent.mjs.LEGAL.txt"]:
        src = ROOT / "dist" / file
        if src.exists():
            copy(src, f"lib/cordiact/{file}")
    for file in ["cordiact.svg", "cordiact.desktop"]:
        copy(ROOT / "assets" / file, "share/" + file)
    for file in ["LICENSE", "README.md", "Cargo.lock", "pnpm-lock.yaml"]:
        copy(ROOT / file, file)
    for path in (ROOT / "docs").glob("*.md"):
        copy(path, "docs/" + path.name)
    for path in (ROOT / "docs/images").iterdir():
        if path.suffix in (".png", ".jpg"):
            copy(path, "docs/images/" + path.name)
    copy(ROOT / "packages/sdk/README.md", "packages/sdk/README.md")
    for path in (ROOT / "examples/blank-lines").glob("*.py"):
        copy(path, "examples/blank-lines/" + path.name)
    for path in (ROOT / "artifacts").glob("cordiact-*.tgz"):
        copy(path, "examples/" + path.name)
    notices(root)


def main():
    if MACHINE not in ("aarch64", "x86_64") or run(NODE / "bin/node", "--version") != "v26.15.1":
        sys.exit("Expected a native x86_64 or aarch64 Node.js 26.15.1 build")
    info = {"format": 1, "machine": MACHINE, "parts": [], "files": {},
            "version": tomllib.loads((ROOT / "Cargo.toml").read_text())["workspace"]["package"]["version"],
            "commit": run("git", "rev-parse", "HEAD"), "node": run(NODE / "bin/node", "-v"),
            "rust": run("rustc", "--version")}
    OUTPUT.mkdir(parents=True, exist_ok=True)
    for stale in OUTPUT.glob("cordiact-*.part*"):
        stale.unlink()
    with tempfile.TemporaryDirectory() as work:
        root = Path(work) / "tree"
        archive = Path(work) / f"cordiact-{MACHINE}.tar.xz"
        build(root)
        mtime = int(run("git", "show", "-s", "--format=%ct", "HEAD"))
        with tarfile.open(archive, "w:xz", preset=5) as tar:
            for file in sorted(p for p in root.rglob("*") if p.is_file()):
                name = file.relative_to(root).as_posix()
                info["files"][name] = digest(file)
                item = tar.gettarinfo(str(file), name)
                item.mtime, item.uid, item.gid, item.uname, item.gname = mtime, 0, 0, "", ""
                with file.open("rb") as f:
                    tar.addfile(item, f)
        info["sha256"] = digest(archive)
        info["bytes"] = archive.stat().st_size
        with archive.open("rb") as f:
            while part := f.read(SIZE):
                dest = OUTPUT / f'{archive.name}.part{len(info["parts"]):02}'
                dest.write_bytes(part)
                info["parts"].append({"name": dest.name, "bytes": len(part), "sha256": sha256(part).hexdigest()})
    (OUTPUT / "manifest.json").write_text(json.dumps(info, indent=2, sort_keys=True) + "\n")
    shutil.copyfile(ROOT / "scripts/install.py", OUTPUT / "install.py")
    (OUTPUT / "INSTALL.txt").write_text(
        "CordiAct for Linux · Debian 12 (glibc 2.36) · Python 3.11+\n"
        "将所有分卷、manifest.json 和 install.py 放在同一目录，先核对下载来源和 SHA256SUMS。\n"
        "正式安装前将校验程序版本和内置 Agent 启动状态，失败时保留原有版本。\n"
        "sha256sum -c SHA256SUMS\npython3 install.py --check\npython3 install.py\n"
        "~/.local/bin/cordiact doctor\n"
        "~/.local/bin/cordiact -C /path/to/project\n~/.local/bin/cordiact-gui -C /path/to/project\n"
        "离线示例与授权说明见 ~/.local/opt/cordiact/current/README.md\n"
        "卸载  python3 install.py --remove\n")
    (OUTPUT / "SHA256SUMS").write_text("".join(
        f"{digest(p)}  {p.name}\n" for p in sorted(OUTPUT.iterdir()) if p.name != "SHA256SUMS"))
    print(json.dumps({k: v for k, v in info.items() if k != "files"}, indent=2))


if __name__ == "__main__":
    main()
