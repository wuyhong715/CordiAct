#!/usr/bin/env python3
"""Prepare an APK asset tree from a Linux rootfs archive and a publisher key."""

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile


def publish(args):
    output = args.output.absolute()
    if output.exists() or output.is_symlink():
        raise ValueError("Choose a new output directory")
    if not re.fullmatch(r"[a-z0-9][a-z0-9._-]{0,63}", args.id):
        raise ValueError("Invalid rootfs id")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._+-]{0,63}", args.version):
        raise ValueError("Invalid rootfs version")
    der = subprocess.check_output(["openssl", "pkey", "-in", args.key, "-pubout", "-outform", "DER"])
    description = subprocess.check_output(
        ["openssl", "pkey", "-pubin", "-inform", "DER", "-text", "-noout"], input=der
    )
    if b"ASN1 OID: prime256v1\n" not in description:
        raise ValueError("Use an ECDSA P-256 publisher key")

    scratch = Path(tempfile.mkdtemp(prefix=".cordiact-rootfs-", dir=output.parent))
    try:
        assets = scratch / "linux" / "rootfs"
        assets.mkdir(parents=True)
        copy = assets / "archive.tar.gz"
        checksum = hashlib.sha256()
        size = 0
        with args.archive.open("rb") as source, copy.open("xb") as destination:
            for block in iter(lambda: source.read(1024 * 1024), b""):
                size += len(block)
                if size > 4 * 1024**3:
                    raise ValueError("Rootfs archive exceeds the size limit")
                checksum.update(block)
                destination.write(block)
        if size == 0:
            raise ValueError("Rootfs archive is empty")
        digest = checksum.hexdigest()
        # Android's asset merger expands files ending in .gz. Keep the signed bytes intact.
        copy.rename(assets / f"{digest}.tgz")
        manifest = f"CordiAct Linux rootfs tar.gz\n1\n{args.id}\n{args.version}\n{args.abi}\n{size}\n{digest}\n"
        signed_bytes = manifest.encode()
        signature = subprocess.check_output(["openssl", "dgst", "-sha256", "-sign", args.key], input=signed_bytes)
        reference = hashlib.sha256(signed_bytes).hexdigest()
        (assets / f"{reference}.manifest").write_bytes(signed_bytes)
        (assets / f"{reference}.sig").write_bytes(signature)
        (assets / "publisher.der").write_bytes(der)
        os.rename(scratch, output)
    finally:
        if scratch.exists():
            shutil.rmtree(scratch)
    print(manifest, end="")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("id")
    parser.add_argument("version")
    parser.add_argument("abi", choices=["arm64-v8a", "x86_64"])
    parser.add_argument("archive", type=Path)
    parser.add_argument("key", type=Path)
    parser.add_argument("output", type=Path)
    arguments = parser.parse_args()
    try:
        publish(arguments)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")
