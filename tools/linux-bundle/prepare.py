#!/usr/bin/env python3
"""Build the Android PRoot and signed Debian bundle from pinned sources."""

import argparse
import gzip
import hashlib
import os
from pathlib import Path
import posixpath
import shlex
import shutil
import subprocess
import sys
import tarfile
import tempfile
from collections import deque

RECIPE = Path(__file__).resolve().parent
NDK_VERSION = "27.2.12479018"
DEBIAN_VERSION = "13.8-dev-20261123"
SNAPSHOT = "https://snapshot.debian.org/archive/debian/20261123T000000Z/"
SNAPSHOT_EPOCH = "1795392000"
IN_RELEASE = (
    "InRelease", f"{SNAPSHOT}dists/trixie/InRelease",
    "bfacad4ca61899ce20d4a0d439f29339f66541561b67506364efb88e27dee870",
)
DEVELOPMENT_PACKAGES = (
    "ca-certificates", "git", "openssh-client", "curl", "patch", "build-essential",
    "cmake", "ninja-build", "pkgconf", "python3-venv", "openjdk-21-jdk-headless",
    "gdb", "gdbserver", "strace",
)
PROOT = (
    "proot-5.1.107.104.zip",
    "https://codeload.github.com/termux/proot/zip/refs/tags/v5.1.107.104",
    "7d4886c519b743afcdb30a0b796038c7bf58ecd3447e9edb517062ba3ca15de8",
)
TALLOC = (
    "talloc-2.5.0.tar.gz",
    "https://download.samba.org/pub/talloc/talloc-2.5.0.tar.gz",
    "912afa237510ae542a7733998eb18a12bcda35ab6729c8e2ddb43e8d0ebab007",
)
TARGETS = {
    "arm64-v8a": ("arm64", "aarch64-linux-android26", "arm64", "01443c1e1a29e531ccad5a46fefa6df490d2189c49f7955904aecdbb0fe86fdc"),
    "x86_64": ("amd64", "x86_64-linux-android26", "x64", "14b342e71204f811bde6153be8e04b62aef63c236fef92b55f9c83154b409647"),
}


def download(directory, entry):
    name, url, expected = entry
    output = directory / name
    result = subprocess.run(
        ["curl", "--fail", "--silent", "--show-error", "--location", "--retry", "3",
         "--max-time", "150", "--proto", "=https", "--proto-redir", "=https",
         "--output", output, url],
    )
    if result.returncode:
        raise OSError(f"Download failed for {name}, curl exited with {result.returncode}")
    with output.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    if actual != expected:
        raise ValueError(f"SHA-256 mismatch for {name}: {actual}")
    return output


def archive_path(path):
    normalized = path.removeprefix("./").rstrip("/")
    if (not normalized or "\\" in normalized or
            any(part in ("", ".", "..") for part in normalized.split("/"))):
        raise ValueError(f"Unsupported Debian archive path: {path}")
    return normalized


def has_link_target(path, entries):
    """Walk components as the file system will, including '..' after symlinks."""
    pending = deque(path.split("/"))
    parents = []
    followed = 0
    while pending:
        component = pending.popleft()
        if component in ("", "."):
            continue
        if component == "..":
            if not parents:
                raise ValueError(f"Symlink escapes the image: {path}")
            parents.pop()
            continue
        entry = entries.get("/".join([*parents, component]))
        if entry is None or (pending and not (entry.isdir() or entry.issym())):
            return False
        if entry.issym():
            followed += 1
            if followed > 40:
                raise ValueError(f"Cyclic or excessively deep symlink: {path}")
            pending.extendleft(reversed(entry.linkname.split("/")))
        else:
            parents.append(component)
    return True


def normalize_rootfs(rootfs, output, debian_arch):
    """Repack Debian in the stricter CordiAct archive format."""
    with tarfile.open(rootfs, "r:*") as source:
        entries = {}
        for entry in source:
            if entry.isdir() and entry.name in (".", "./"):
                continue
            name = archive_path(entry.name)
            if name.startswith("dev/") and (entry.ischr() or entry.isblk() or entry.isfifo()):
                # The Android runtime supplies only its explicitly allowed devices.
                continue
            if name in entries or not (entry.isdir() or entry.isfile() or entry.islnk() or entry.issym()):
                raise ValueError(f"Unsupported or duplicate entry: {name}")
            entry.name = name
            entry.pax_headers = {}
            entry.mode &= 0o777
            if entry.issym() and entry.linkname.startswith("/"):
                entry.linkname = posixpath.relpath(entry.linkname.lstrip("/") or ".", posixpath.dirname(name) or ".")
            if entry.issym():
                target = posixpath.normpath(posixpath.join(posixpath.dirname(name), entry.linkname))
                if target == ".." or target.startswith("../"):
                    raise ValueError(f"Symlink escapes the image: {name}")
            if entry.islnk():
                entry.linkname = archive_path(entry.linkname)
            entries[name] = entry

        workspace = tarfile.TarInfo("workspace")
        workspace.type = tarfile.DIRTYPE
        workspace.mode = 0o755
        entries.setdefault(workspace.name, workspace)

        # glibc's $ORIGIN lookup can require procfs. Put libjli on its default
        # library search path so the Java launchers also work without a proc mount.
        java_launcher = tarfile.TarInfo("usr/lib/libjli.so")
        java_launcher.type = tarfile.SYMTYPE
        java_launcher.linkname = f"jvm/java-21-openjdk-{debian_arch}/lib/libjli.so"
        entries[java_launcher.name] = java_launcher
        for name in (
            "usr/bin/bash", "usr/bin/prlimit", "usr/bin/env", "usr/bin/git", "usr/bin/patch",
            "usr/bin/cc", "usr/bin/c++", "usr/bin/make", "usr/bin/cmake", "usr/bin/ninja",
            "usr/bin/python3", "usr/local/bin/node", "usr/local/bin/npm", "usr/bin/javac",
            "usr/bin/gdb", "usr/bin/gdbserver", "usr/bin/strace", java_launcher.name,
        ):
            if not has_link_target(name, entries):
                raise ValueError(f"Debian rootfs is missing {name}")

        with output.open("wb") as compressed:
            with gzip.GzipFile(filename="", fileobj=compressed, mode="wb", mtime=0, compresslevel=6) as stream:
                with tarfile.open(fileobj=stream, mode="w|", format=tarfile.PAX_FORMAT) as archive:
                    regular_files = set()
                    for name, entry in entries.items():
                        if entry.issym() and not has_link_target(name, entries):
                            # Packages can leave alternatives for omitted translations and documentation.
                            print(f"Omitting missing target for {name}", flush=True)
                            continue
                        if entry.islnk() and entry.linkname not in regular_files:
                            raise ValueError(f"Hard link target must be an earlier file: {name}")
                        if entry.isfile():
                            with source.extractfile(entry) as content:
                                archive.addfile(entry, content)
                            regular_files.add(name)
                        else:
                            archive.addfile(entry)


def build_rootfs(args):
    output = args.output.absolute()
    if output.exists() or output.is_symlink():
        raise ValueError("Choose a new output file")
    debian_arch, _, node_arch, node_sha256 = TARGETS[args.abi]
    node_version = (RECIPE.parent.parent / ".node-version").read_text().strip()
    version = "24.19.0"
    if version.split(".")[0] != node_version:
        raise ValueError("The Debian Node.js pin must match the repository's Node major version")
    node_name = f"node-v{version}-linux-{node_arch}.tar.xz"
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".cordiact-rootfs-", dir=output.parent) as scratch:
        temporary = Path(scratch)
        download(temporary, IN_RELEASE)
        node = download(temporary, (node_name, f"https://nodejs.org/dist/v{version}/{node_name}", node_sha256))
        raw = temporary / "debian.tar"
        node_install = (
            'mkdir -p "$1/usr/local" && '
            f'tar -xJf {shlex.quote(str(node))} --strip-components=1 --no-same-owner -C "$1/usr/local"'
        )
        subprocess.run(
            ["mmdebstrap", "--mode=auto", "--variant=minbase", "--format=tar",
             f"--architectures={debian_arch}", f"--include={','.join(DEVELOPMENT_PACKAGES)}",
             "--keyring=/usr/share/keyrings/debian-archive-keyring.gpg",
             '--aptopt=Acquire::Retries "2"', '--aptopt=Acquire::https::Timeout "30"',
             "--skip=setup/etc/resolv.conf", "--skip=setup/etc/hostname", "--skip=setup/etc/hosts",
             f"--customize-hook={node_install}",
             "trixie", raw, f"deb [check-valid-until=no] {SNAPSHOT} trixie main"],
            env={**os.environ, "SOURCE_DATE_EPOCH": SNAPSHOT_EPOCH},
            check=True,
        )
        archive = temporary / "rootfs.tar.gz"
        normalize_rootfs(raw, archive, debian_arch)
        os.link(archive, output)
    print(f"Debian development rootfs {DEBIAN_VERSION} ({args.abi}) ready at {output}")


def sign_rootfs(args, abi, archive, temporary, assets):
    signed = temporary / f"signed-{abi}"
    subprocess.run(
        [sys.executable, RECIPE.parent / "sign-linux-rootfs.py", "debian", DEBIAN_VERSION,
         abi, archive, args.publisher_key, signed],
        check=True,
    )
    for artifact in (signed / "linux" / "rootfs").iterdir():
        dst = assets / artifact.name
        if dst.exists():
            if artifact.read_bytes() != dst.read_bytes():
                raise ValueError(f"Conflicting signed artifact: {artifact.name}")
        else:
            artifact.rename(dst)


def sign_empty_revocation_catalog(publisher_key, assets):
    """Publish a signed empty revocation catalog for the current bundle."""
    catalog = b"CordiAct Linux rootfs revocations\n1\n"
    catalog_path = assets / "revocations"
    signature_path = assets / "revocations.sig"
    catalog_path.write_bytes(catalog)
    signature = subprocess.check_output(["openssl", "dgst", "-sha256", "-sign", publisher_key], input=catalog)
    signature_path.write_bytes(signature)


def verify_rootfs_architecture(archive, abi):
    machines = {"arm64-v8a": 183, "x86_64": 62}
    with tarfile.open(archive, "r|gz") as rootfs:
        for entry in rootfs:
            if entry.name == "usr/bin/bash" and entry.isfile() and entry.mode & 0o100:
                with rootfs.extractfile(entry) as executable:
                    header = executable.read(20)
                if (len(header) == 20 and header.startswith(b"\x7fELF\x02\x01")
                        and int.from_bytes(header[18:20], "little") == machines[abi]):
                    return
                break
    raise ValueError(f"Expected an executable {abi} Bash in {archive}")


def prepare(args):
    output = args.output.absolute()
    if output.exists() or output.is_symlink():
        raise ValueError("Choose a new output directory")
    ndk_bin = args.android_sdk.resolve() / "ndk" / NDK_VERSION / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    if not (ndk_bin / "llvm-readelf").is_file():
        raise ValueError(f"Install Android NDK {NDK_VERSION} for Linux x86_64")
    images = {abi: args.rootfs_dir.resolve() / f"rootfs-{abi}.tar.gz" for abi in TARGETS}
    for abi, image in images.items():
        if not image.is_file() or image.stat().st_size == 0:
            raise ValueError(f"Missing developer rootfs: {image}")
        verify_rootfs_architecture(image, abi)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".cordiact-linux-", dir=output.parent) as scratch:
        temporary = Path(scratch)
        bundle = temporary / "bundle"
        sources = bundle / "native-sources"
        sources.mkdir(parents=True)
        assets = bundle / "assets/linux/rootfs"
        assets.mkdir(parents=True)
        for source in (PROOT, TALLOC):
            download(sources, source)
        for filename in ("build-native.sh", "offline.c", "proot-android-rename.patch", "talloc-android-cross-answers.txt"):
            shutil.copyfile(RECIPE / filename, sources / filename)

        for abi, (_, target, _, _) in TARGETS.items():
            build = temporary / abi
            build.mkdir()
            destination = bundle / "jniLibs" / abi
            subprocess.run(["bash", RECIPE / "build-native.sh", abi, target, ndk_bin, sources, destination],
                           cwd=build, check=True)
            licenses = bundle / "assets/linux/licenses"
            if not licenses.exists():
                licenses.mkdir()
                shutil.copyfile(build / "source/proot-5.1.107.104/COPYING", licenses / "PRoot.txt")
                shutil.copyfile(build / "source/talloc-2.5.0/LICENSE", licenses / "talloc.txt")
            sign_rootfs(args, abi, images[abi], temporary, assets)
        sign_empty_revocation_catalog(args.publisher_key, assets)
        os.rename(bundle, output)
    print(f"Linux bundle ready at {output}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    subcommands = parser.add_subparsers(required=True)
    rootfs_args = subcommands.add_parser("rootfs", help="Build the Debian development image for one ABI")
    rootfs_args.add_argument("--abi", choices=TARGETS, required=True)
    rootfs_args.add_argument("--output", required=True, type=Path)
    rootfs_args.set_defaults(run=build_rootfs)
    bundle_args = subcommands.add_parser("bundle", help="Build the PRoot binaries and sign both rootfs images")
    bundle_args.add_argument("--android-sdk", required=True, type=Path)
    bundle_args.add_argument("--rootfs-dir", required=True, type=Path)
    bundle_args.add_argument("--publisher-key", required=True, type=Path)
    bundle_args.add_argument("--output", required=True, type=Path)
    bundle_args.set_defaults(run=prepare)
    try:
        arguments = parser.parse_args()
        arguments.run(arguments)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")
