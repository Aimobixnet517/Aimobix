#!/usr/bin/env bash
# Fetch pinned OpenVPN3 + crypto dependencies for the TunnelBear OpenVPN method.
#
# The TunnelBear method embeds the official OpenVPN 3 C++ core (MPL-2.0) and builds
# it through app/src/main/cpp/CMakeLists.txt. Sources are NOT committed to the repo:
# they are downloaded here with pinned versions + SHA256 verification so builds are
# reproducible. Requires network access to codeload.github.com (GitHub).
#
# Usage:  ./scripts/fetch-openvpn-deps.sh
# Env:    OPENVPN_DEPS_CACHE  override download cache dir (default <repo>/.cache/openvpn-deps)
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/third_party"
CACHE="${OPENVPN_DEPS_CACHE:-$ROOT/.cache/openvpn-deps}"
mkdir -p "$DEST" "$CACHE"

# name  url  sha256  dest-dir
fetch() {
  local name="$1" url="$2" sha="$3" out="$4"
  local tar="$CACHE/$name"
  if [ ! -f "$tar" ] || ! echo "$sha  $tar" | sha256sum -c - >/dev/null 2>&1; then
    echo "[openvpn-deps] downloading $name"
    curl -fsSL --retry 3 --retry-delay 2 "$url" -o "$tar.tmp"
    if ! echo "$sha  $tar.tmp" | sha256sum -c - >/dev/null 2>&1; then
      echo "[openvpn-deps] ERROR: SHA256 mismatch for $name" >&2
      rm -f "$tar.tmp"
      exit 1
    fi
    mv "$tar.tmp" "$tar"
  else
    echo "[openvpn-deps] cache hit $name"
  fi
  rm -rf "$DEST/$out"
  mkdir -p "$DEST/$out"
  tar -xzf "$tar" -C "$DEST/$out" --strip-components=1
  echo "[openvpn-deps] extracted -> third_party/$out"
}

# Pinned dependency set (verified against the OpenVPN3 core commit below).
#   openvpn3  736792f13868fe0a387c98f531a965e16ff4f173  (MPL-2.0 OR AGPL-3.0-only w/ openvpn exception)
#   mbedtls   3.6.7 LTS (Apache-2.0)
#   asio      1.30.2 header-only (Boost-1.0)
#   fmt       11.1.4 (MIT)
fetch openvpn3.tar.gz \
  "https://codeload.github.com/OpenVPN/openvpn3/tar.gz/736792f13868fe0a387c98f531a965e16ff4f173" \
  "8a8df0635790afee503636b3fad9fb4ef10ae51eff0751c2f815ba06a188cd19" \
  openvpn3

fetch mbedtls-3.6.7.tar.gz \
  "https://codeload.github.com/Mbed-TLS/mbedtls/tar.gz/refs/tags/mbedtls-3.6.7" \
  "807f0a1cc7c63b571180e9efeb6236b677e550869eb0442ace33aa9c69055fcc" \
  mbedtls

# mbedtls's `framework` directory is a git submodule (Mbed-TLS/mbedtls-framework)
# and is NOT part of the tag tarball; mbedtls's CMakeLists.txt hard-fails without
# it. Fetch the exact submodule commit pinned by the mbedtls-3.6.7 tag tree.
fetch mbedtls-framework.tar.gz \
  "https://codeload.github.com/Mbed-TLS/mbedtls-framework/tar.gz/dde0c4a0e448a0552f18817dcea633bb851fd288" \
  "3b0d4864fa877dc9165b90ff3d5b68505c6176c0b22d317d99fe8c89a993e9fd" \
  mbedtls/framework

fetch asio-1-30-2.tar.gz \
  "https://codeload.github.com/chriskohlhoff/asio/tar.gz/refs/tags/asio-1-30-2" \
  "755bd7f85a4b269c67ae0ea254907c078d408cce8e1a352ad2ed664d233780e8" \
  asio

fetch fmt-11.1.4.tar.gz \
  "https://codeload.github.com/fmtlib/fmt/tar.gz/refs/tags/11.1.4" \
  "ac366b7b4c2e9f0dde63a59b3feb5ee59b67974b14ee5dc9ea8ad78aa2c1ee1e" \
  fmt

# Sanity: the exact sources the native build compiles must exist.
for required in \
  "openvpn3/client/ovpncli.cpp" \
  "openvpn3/client/ovpncli.hpp" \
  "openvpn3/openvpn/crypto/data_epoch.cpp" \
  "mbedtls/CMakeLists.txt" \
  "mbedtls/framework/CMakeLists.txt" \
  "asio/asio/include/asio.hpp" \
  "fmt/CMakeLists.txt"; do
  if [ ! -f "$DEST/$required" ]; then
    echo "[openvpn-deps] ERROR: missing $required after extraction" >&2
    exit 1
  fi
done

echo "[openvpn-deps] OK: all pinned OpenVPN dependencies ready in third_party/"
