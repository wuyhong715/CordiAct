#!/usr/bin/env bash
# Install exactly the official Linux runtime that will be shipped to the guest.
set -euo pipefail
dest=${1:?Supply the destination directory}
case "$(uname -m)" in
  x86_64) arch=x64; sum=382e7f8a496c242fcfa2063d23d7904cb5b0629a6cb059e26548f047511e41ae ;;
  aarch64) arch=arm64; sum=47740c479c839dec174bfffccda8207540211c4d33031759fa168472f2fa6420 ;;
  *) echo 'Unsupported Linux architecture' >&2; exit 1 ;;
esac
archive="node-v26.15.1-linux-$arch.tar.xz"
mkdir -p "$dest"
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
curl --proto '=https' --fail --show-error --location --retry 3 \
  -o "$temp/$archive" "https://nodejs.org/dist/v26.15.1/$archive"
printf '%s  %s\n' "$sum" "$temp/$archive" | sha256sum --check
tar -xJf "$temp/$archive" --strip-components=1 --no-same-owner -C "$dest"
"$dest/bin/node" --version
