#!/usr/bin/env bash
# Prepare pinned Tor and pluggable transport inputs for the Android build.
# Native artifacts are generated outside version control.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TOR_SRC_COMMIT=a51d7e7ef9835258050644d33d27bcc7ccd34f21
GPMAVEN_COMMIT=58e3c99797f7a80cca6ab4a898c54bdcd96d5d9a
IPTPROXY_COMMIT=9f533ed6a3946487941e4a4a97fbc3ff8087966b
DNSTT_COMMIT=f1b9b97a269f83bad41d2ceef291b4d2c161cd11
BYEDPI_COMMIT=97bdf6b4735ae0d004bed76aee4af0372cd55ab7
GOMOBILE_VERSION=v0.0.0-20261202152028-1141fba19917
OUT="${ROOT}/app/build/generated/aimobix-tor"
AAR_OUT="${ROOT}/app/libs/iptproxy-shaded.aar"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "${ROOT}/app/libs" "$(dirname "$OUT")"
# CI calls this in a clean checkout. Fail rather than replacing unknown files.
[[ ! -e "$OUT" && ! -e "$AAR_OUT" ]] || { echo 'Tor output already exists' >&2; exit 1; }

git clone -q --filter=blob:none --no-checkout https://github.com/guardianproject/gpmaven.git "$WORK/maven"
git -C "$WORK/maven" fetch -q --depth=1 origin "$GPMAVEN_COMMIT"
git -C "$WORK/maven" show "$GPMAVEN_COMMIT:info/guardianproject/tor-android/0.4.9.18.1/tor-android-0.4.9.18.1.aar" > "$WORK/tor.aar"
git clone -q --no-checkout https://github.com/guardianproject/tor-android.git "$WORK/tor-src"
git -C "$WORK/tor-src" fetch -q --depth=1 origin "$TOR_SRC_COMMIT"
mkdir -p "$OUT"
python3 "$ROOT/scripts/prepare-tor-compat.py" "$WORK/tor-src" "$OUT/compat"
python3 "$ROOT/scripts/extract-tor-native.py" "$WORK/tor.aar" "$OUT/jni"
python3 "$ROOT/scripts/extract-tor-geoip.py" "$WORK/tor.aar" "$OUT/assets/tor-geoip"

git clone -q --no-checkout https://github.com/tladesignz/IPtProxy.git "$WORK/iptproxy"
git -C "$WORK/iptproxy" fetch -q --depth=1 origin "$IPTPROXY_COMMIT"
git -C "$WORK/iptproxy" checkout -q --detach "$IPTPROXY_COMMIT"
[[ "$(git -C "$WORK/iptproxy" rev-parse HEAD:dnstt)" == "$DNSTT_COMMIT" ]]
git -C "$WORK/iptproxy" submodule update -q --init dnstt
[[ "$(git -C "$WORK/iptproxy/dnstt" rev-parse HEAD)" == "$DNSTT_COMMIT" ]]
export PATH="$(go env GOPATH)/bin:$PATH"
go install "golang.org/x/mobile/cmd/gomobile@${GOMOBILE_VERSION}" "golang.org/x/mobile/cmd/gobind@${GOMOBILE_VERSION}"
gomobile init
(
  cd "$WORK/iptproxy/IPtProxy.go"
  go mod verify
  gomobile bind -target=android/arm,android/arm64 -androidapi=24 \
    -ldflags='-s -w -checklinkname=0' -tags=netcgo -trimpath -o "$WORK/iptproxy.aar" .
)
python3 "$ROOT/scripts/shade-iptproxy-aar.py" "$WORK/iptproxy.aar" "$AAR_OUT"
test -s "$OUT/compat/java/org/torproject/jni/TorService.java"
test -s "$OUT/jni/arm64-v8a/libtor.so"
test -s "$OUT/jni/armeabi-v7a/libtor.so"

# ByeDPI (MIT): the local desync proxy behind the SNI setting. Built as an executable named like a
# library so Android extracts it next to the other native code.
git init -q "$WORK/byedpi"
git -C "$WORK/byedpi" fetch -q --depth=1 https://github.com/hufrea/byedpi.git "$BYEDPI_COMMIT"
git -C "$WORK/byedpi" checkout -q --detach FETCH_HEAD
TOOLCHAIN="${ANDROID_NDK_HOME:?}/toolchains/llvm/prebuilt/linux-x86_64/bin"
for target in arm64-v8a:aarch64-linux-android24 armeabi-v7a:armv7a-linux-androideabi24; do
  (cd "$WORK/byedpi" && "$TOOLCHAIN/${target#*:}-clang" -D_DEFAULT_SOURCE -I. -std=c99 -O2 -fPIE -pie \
    -Wl,-z,max-page-size=16384 -s packets.c main.c conev.c proxy.c desync.c mpool.c extend.c \
    -o "$OUT/jni/${target%:*}/libciadpi.so")
  test -s "$OUT/jni/${target%:*}/libciadpi.so"
done
