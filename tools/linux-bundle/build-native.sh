#!/usr/bin/env bash
set -euo pipefail

# Invoked in a fresh workspace by prepare.py after source checksum verification.
abi=$1
target=$2
ndk_bin=$3
input_dir=$4
output_dir=$5
recipe_dir=$(cd "$(dirname "$0")" && pwd -P)
source_dir="$PWD/source"
mkdir -p "$source_dir" "$output_dir"
gawk_path="$(command -v gawk)" || { printf '%s\n' "GNU awk is required to build the PRoot loader" >&2; exit 1; }
mkdir "$PWD/host-tools"
ln -s "$ndk_bin/llvm-readelf" "$PWD/host-tools/readelf"
ln -s "$gawk_path" "$PWD/host-tools/awk"
export PATH="$PWD/host-tools:$PATH"
unzip -q "$input_dir/proot-5.1.107.104.zip" -d "$source_dir"
tar -xzf "$input_dir/talloc-2.5.0.tar.gz" -C "$source_dir"

compiler="$ndk_bin/$target-clang"
talloc="$source_dir/talloc-2.5.0"
(
    cd "$talloc"
    export CC="$compiler" AR="$ndk_bin/llvm-ar" RANLIB="$ndk_bin/llvm-ranlib"
    export CFLAGS="-fPIC -ffile-prefix-map=$source_dir=."
    ./configure --disable-rpath --disable-python --cross-compile \
        --cross-answers="$recipe_dir/talloc-android-cross-answers.txt"
    make -j1
)
# Use Waf's PIC talloc object and its matching libreplace objects.
talloc_build="$talloc/bin/default"
"$ndk_bin/llvm-ar" rcs "$source_dir/libtalloc.a" \
    "$talloc_build/talloc.c.5.o" \
    "$talloc_build/lib/replace/replace.c.1.o" "$talloc_build/lib/replace/closefrom.c.1.o"

proot="$source_dir/proot-5.1.107.104/src"
(
    cd "$proot"
    patch -p1 < "$recipe_dir/proot-android-rename.patch"
    # This Android-only source uses strcmp and memset without their declaration.
    sed -i '/^#include <stdlib.h>$/a#include <string.h>' extension/ashmem_memfd/ashmem_memfd.c
    export CFLAGS="-I$talloc -DARG_MAX=131072 -DVERSION=\\\"5.1.107.104\\\" -ffile-prefix-map=$source_dir=."
    export LDFLAGS="-L$source_dir"
    # The app supplies the executable loader path in PROOT_LOADER.
    export PROOT_UNBUNDLE_LOADER=/system
    make -j1 GIT=false HAS_LOADER_32BIT= CC="$compiler" \
        LD="$compiler -Wl,-z,max-page-size=16384" STRIP="$ndk_bin/llvm-strip"
)
"$ndk_bin/llvm-strip" --strip-all "$proot/proot" "$proot/loader/loader"
install -m 0755 "$proot/proot" "$output_dir/libcordiact_proot.so"
install -m 0755 "$proot/loader/loader" "$output_dir/libcordiact_proot_loader.so"
"$compiler" -std=c11 -D_GNU_SOURCE -Wall -Wextra -Werror -O2 -fPIE -pie \
    -Wl,-z,max-page-size=16384 -Wl,-z,noexecstack \
    "$recipe_dir/offline.c" -o "$output_dir/libcordiact_proot_offline.so"
"$ndk_bin/llvm-strip" --strip-all "$output_dir/libcordiact_proot_offline.so"

case "$abi" in
    arm64-v8a) machine=AArch64 ;;
    x86_64) machine='Advanced Micro Devices X86-64' ;;
    *) exit 2 ;;
esac
for elf in "$output_dir"/*.so; do
    "$ndk_bin/llvm-readelf" -hW "$elf" | grep -Eq "Machine: +$machine$"
    "$ndk_bin/llvm-readelf" -lW "$elf" | awk '
        $1 == "LOAD" { load++; if ($NF != "0x4000") exit 1 }
        END { if (!load) exit 1 }
    '
done
