#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
version=v2.0.44
digest=f79bc5667f5469dc8de62e995c0e1df010a8e4b5f6273798ec048ecc7759b70c
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
curl -fsSL --retry 3 "https://github.com/Psiphon-Labs/psiphon-tunnel-core/releases/download/$version/Psiphon-Android-Library.zip" -o "$tmp/sdk.zip"
echo "$digest  $tmp/sdk.zip" | sha256sum -c -
unzip -p "$tmp/sdk.zip" Psiphon-Android-Library/ca.psiphon.aar > "$tmp/core.aar"
mkdir -p app/libs
python3 scripts/shade-iptproxy-aar.py --psiphon "$tmp/core.aar" app/libs/psiphon.aar
