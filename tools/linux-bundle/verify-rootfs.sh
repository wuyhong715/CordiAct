#!/usr/bin/env bash
set -euo pipefail

repo=$(cd "$(dirname "$0")/../.." && pwd -P)
archive=$1
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
guest="$scratch/guest"
mkdir "$guest"
tar -xzf "$archive" --no-same-owner -C "$guest"

for device in null:3 zero:5 random:8 urandom:9; do
    mknod -m 0666 "$guest/dev/${device%:*}" c 1 "${device#*:}"
done
install -m 0644 "$repo/app/src/androidTest/assets/linux/development.sh" "$guest/workspace/development.sh"

if [[ $# == 2 ]]; then
    launcher=$2
else
    launcher="$scratch/offline"
    cc -std=c11 -D_GNU_SOURCE -Wall -Wextra -Werror -O2 \
        "$repo/tools/linux-bundle/offline.c" -o "$launcher"
fi
env -i "$launcher" "$(command -v chroot)" "$guest" /usr/bin/prlimit --as=4294967296 -- \
    /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin LANG=C.UTF-8 \
    /usr/bin/bash /workspace/development.sh
