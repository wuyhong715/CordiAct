#!/usr/bin/env python3
"""Offline user installation. Run next to manifest.json and all .partNN files."""
import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tarfile
import tempfile

SOURCE = Path(__file__).resolve().parent
PROGRAMS = ("cordiact",)
REQUIRED = {f"bin/{p}" for p in PROGRAMS} | {
    "lib/cordiact/node", "lib/cordiact/cordiactd", "lib/cordiact/cli.mjs",
    "lib/cordiact/codex.json", "lib/cordiact/cell.mjs", "lib/cordiact/codex-resources/bwrap", "NOTICE",
    "LICENSE", "share/cordiact.svg", "share/cordiact.desktop",
}


def check(condition, message):
    if not condition:
        raise SystemExit(message)


def digest(path):
    h = sha256()
    with path.open("rb") as src:
        while data := src.read(256 * 1024):
            h.update(data)
    return h.hexdigest()


def reconstruct(info, output):
    check(info["format"] == 2, "无法识别安装清单")
    check(platform.system() == "Linux" and platform.machine() == info["machine"], "系统或 CPU 架构不匹配")
    check(0 < len(info["parts"]) <= 16, "分卷数无效")
    with output.open("xb") as archive:
        for i, part in enumerate(info["parts"]):
            name = f'cordiact-{info["machine"]}.tar.xz.part{i:02}'
            path = SOURCE / name
            check(part["name"] == name and path.is_file(), f"缺少分卷或顺序不一致 {name}")
            check(path.stat().st_size == part["bytes"] <= 32 * 1024 * 1024, f"分卷大小无效 {name}")
            check(digest(path) == part["sha256"], f"分卷校验失败 {name}")
            with path.open("rb") as source:
                shutil.copyfileobj(source, archive)
    check(digest(output) == info["sha256"], "完整归档校验失败")


def extract(info, archive, target):
    seen = set()
    total = 0
    with tarfile.open(archive, mode="r|xz") as tar:
        for item in tar:
            total += item.size
            path = Path(item.name)
            check(total <= 512 * 1024 * 1024 and item.isfile() and item.name not in seen
                  and str(path) == item.name and not path.is_absolute() and ".." not in path.parts
                  and item.name in info["files"], "安装归档包含无效文件")
            seen.add(item.name)
            dest = target / path
            dest.parent.mkdir(parents=True, exist_ok=True)
            with tar.extractfile(item) as source, dest.open("xb") as out:
                shutil.copyfileobj(source, out)
            check(digest(dest) == info["files"][item.name], f"安装文件校验失败 {item.name}")
            dest.chmod(0o755 if item.name.startswith("bin/") or item.name in {"lib/cordiact/node", "lib/cordiact/cordiactd", "lib/cordiact/codex-resources/bwrap"} else 0o644)
    check(seen == set(info["files"]) and REQUIRED <= seen, "安装内容不完整")


def probe(target, info):
    # Only run verified, bundled executables. Do not inherit account settings,
    # display or development overrides, and never probe during --check.
    env = {"PATH": "/usr/bin:/bin", "LANG": "C.UTF-8"}
    programs = [("bin/cordiact", f'cordiact {info["version"]} (Codex {info["codex"]} port)'),
                ("lib/cordiact/node", info["node"])]
    try:
        with tempfile.TemporaryDirectory() as home:
            env["HOME"] = home
            for program, expected in programs:
                version = subprocess.check_output(
                    [target / program, "--version"], cwd=home, env=env,
                    stdin=subprocess.DEVNULL, timeout=15, text=True)
                check(version.strip() == expected, f"版本不匹配 {program}，未切换安装版本")
            plugins = subprocess.check_output(
                [target / "bin/cordiact", "plugins", "--json"], cwd=home, env=env,
                stdin=subprocess.DEVNULL, timeout=30, text=True)
            check("codex-loop" in json.loads(plugins), "无法初始化 Agent 组件")
    except (OSError, subprocess.SubprocessError) as error:
        raise SystemExit(
            f"启动检查失败，未切换安装版本。请检查 glibc、libstdc++、libatomic、libssl3 和执行权限。\n{error}"
        ) from None


def link(path, source):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as staging:
        tmp = Path(staging) / "link"
        tmp.symlink_to(source)
        os.replace(tmp, path)


def is_link_to(path, source):
    return path.is_symlink() and path.readlink() == source


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prefix", type=Path, default=Path.home() / ".local")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true", help="仅校验分卷和重组结果")
    mode.add_argument("--remove", action="store_true", help="移除本安装器管理的文件，保留会话、账号和项目")
    args = parser.parse_args()
    prefix = args.prefix.expanduser().resolve()
    check(all(c not in str(prefix) for c in '\n\r"`$\\%'), "安装路径含桌面启动器不支持的字符")
    root = prefix / "opt/cordiact"
    current = root / "current"
    links = {prefix / "bin" / p: current / "bin" / p for p in PROGRAMS}
    links[prefix / "share/applications/cordiact.desktop"] = current / "share/cordiact.desktop"
    links[prefix / "share/icons/hicolor/scalable/apps/cordiact.svg"] = current / "share/cordiact.svg"
    if args.remove:
        for path, source in links.items():
            if is_link_to(path, source):
                path.unlink()
        if current.is_symlink() and current.readlink().parent == root:
            current.unlink()
        for directory in root.glob("linux-*"):
            if re.fullmatch(r"linux-[a-f0-9]{16}", directory.name) and not directory.is_symlink() and (directory / ".installed-by-cordiact").is_file():
                shutil.rmtree(directory)
        print("已移除 CordiAct，用户数据已保留。")
        return
    info = json.loads((SOURCE / "manifest.json").read_text())
    if args.check:
        with tempfile.TemporaryDirectory() as tmp:
            reconstruct(info, Path(tmp) / "verified.tar.xz")
        print("分卷与完整归档校验通过")
        return
    for path, source in links.items():
        check(not os.path.lexists(path) or is_link_to(path, source), f"拒绝覆盖已有文件 {path}")
    check(not os.path.lexists(current) or (current.is_symlink() and current.readlink().parent == root),
          f"请核对已有目录 {current}")
    root.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=root) as work:
        archive = Path(work) / "bundle.tar.xz"
        reconstruct(info, archive)
        staging = Path(work) / "unpacked"
        extract(info, archive, staging)
        probe(staging, info)
        desktop = staging / "share/cordiact.desktop"
        desktop.write_text(desktop.read_text().replace("@PREFIX@", str(prefix)))
        (staging / ".installed-by-cordiact").write_text(info["commit"] + "\n")
        release = root / ("linux-" + info["sha256"][:16])
        if not release.exists():
            staging.rename(release)
        else:
            check(release.is_dir() and not release.is_symlink(), "已存在的安装目录无效")
            for source in staging.rglob("*"):
                if source.is_file():
                    installed = release / source.relative_to(staging)
                    check(installed.is_file() and not installed.is_symlink()
                          and (not os.access(source, os.X_OK) or os.access(installed, os.X_OK))
                          and digest(source) == digest(installed),
                          f"原安装内容已变化 {installed}")
        link(current, release)
        for path, source in links.items():
            link(path, source)
    print(f'已安装 CordiAct {info["version"]} · {info["machine"]}')
    print(f'终端  {prefix}/bin/cordiact -C 项目路径')


if __name__ == "__main__":
    main()
