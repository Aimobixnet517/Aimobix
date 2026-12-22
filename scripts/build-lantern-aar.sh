#!/usr/bin/env bash
# Builds the official Lantern core AAR (liblantern.aar) from getlantern/lantern using gomobile.
# Output: app/libs/liblantern.aar
#
# CRITICAL: Links libc++ statically (matching getlantern/lantern Makefile ANDROID_CGO_ENV)
# because go-libutp is C++ and gomobile does NOT bundle libc++_shared.so. Omitting this
# causes UnsatisfiedLinkError -> NoClassDefFoundError: lantern.io.utils.Opts at runtime.
#
# Licensing: getlantern/lantern is GPLv3. See THIRD_PARTY_NOTICES.md.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="${LANTERN_WORK_DIR:-/tmp/aimobix-lantern-src}"
UPSTREAM_REPO="https://github.com/getlantern/lantern.git"
REF="${1:-$(python3 -c "import json; print(json.load(open('${ROOT_DIR}/engine/lantern-manifest.json'))['engine']['upstreamCommit'])")}"
OUTPUT_AAR="${ROOT_DIR}/app/libs/liblantern.aar"

TAGS="with_gvisor,with_quic,with_wireguard,with_utls,with_grpc"
JAVAPKG="lantern.io"
TARGETS="android/arm64,android/arm"
PAGE_SIZE="16384"

if [[ -z "${ANDROID_HOME:-}" && -z "${ANDROID_SDK_ROOT:-}" ]]; then
  echo "ERROR: ANDROID_HOME or ANDROID_SDK_ROOT must be set." >&2
  exit 1
fi
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT}}"

if [[ -z "${ANDROID_NDK_HOME:-}" && -d "${ANDROID_HOME}/ndk" ]]; then
  if [[ -d "${ANDROID_HOME}/ndk/28.2.13676358" ]]; then
    export ANDROID_NDK_HOME="${ANDROID_HOME}/ndk/28.2.13676358"
  else
    export ANDROID_NDK_HOME="$(ls -1d "${ANDROID_HOME}/ndk"/* 2>/dev/null | sort -V | tail -n 1 || true)"
  fi
fi
if [[ -n "${ANDROID_NDK_HOME:-}" ]]; then
  export NDK_HOME="${ANDROID_NDK_HOME}"
  export ANDROID_NDK_ROOT="${ANDROID_NDK_HOME}"
  echo "==> Using NDK: ${ANDROID_NDK_HOME}"
fi

echo "==> Syncing getlantern/lantern @ ${REF}"
rm -rf "${WORK_DIR}"
mkdir -p "${WORK_DIR}"
git -C "${WORK_DIR}" init -q
git -C "${WORK_DIR}" remote add origin "${UPSTREAM_REPO}"
git -C "${WORK_DIR}" fetch --depth 1 origin "${REF}"
git -C "${WORK_DIR}" checkout -q FETCH_HEAD

GO_VER="$(awk '/^go /{print "go"$2; exit}' "${WORK_DIR}/go.mod")"
GOMOBILE_VER="$(awk -F':= |\\?= ' '/^GOMOBILE_VERSION/{gsub(/[[:space:]]/,"",$2); print $2; exit}' "${WORK_DIR}/Makefile")"
GOMOBILE_VER="${GOMOBILE_VER:-v0.0.0-20260908204917-8b95e45f8d3e}"

echo "==> Toolchain: ${GO_VER}, gomobile ${GOMOBILE_VER}"
export GOTOOLCHAIN="${GO_VER}"

# Keep our app-owned rule-set in the live Radiance configuration. Editing only
# config.json on disk is insufficient once Radiance has loaded it into memory.
RADIANCE_SHA="26fd68e1b6ba456ec7e4e7714f168d02faf48483"
if ! grep -Eq 'github.com/getlantern/radiance v[^[:space:]]*-26fd68e1b6ba([[:space:]]|$)' "${WORK_DIR}/go.mod"; then
  echo "ERROR: Lantern's Radiance version changed; review the Aimobix patch first." >&2
  exit 1
fi
RADIANCE_DIR="${WORK_DIR}/.aimobix-radiance"
git init -q "${RADIANCE_DIR}"
git -C "${RADIANCE_DIR}" remote add origin https://github.com/getlantern/radiance.git
git -C "${RADIANCE_DIR}" fetch --depth 1 origin "${RADIANCE_SHA}"
git -C "${RADIANCE_DIR}" checkout -q FETCH_HEAD
git -C "${RADIANCE_DIR}" apply --check "${ROOT_DIR}/engine/patches/radiance-aimobix-adblock.patch"
git -C "${RADIANCE_DIR}" apply "${ROOT_DIR}/engine/patches/radiance-aimobix-adblock.patch"
(cd "${WORK_DIR}" && go mod edit -replace="github.com/getlantern/radiance=${RADIANCE_DIR}")

go install "golang.org/x/mobile/cmd/gomobile@${GOMOBILE_VER}"
gomobile init
go install "golang.org/x/mobile/cmd/gobind@${GOMOBILE_VER}"

mkdir -p "${ROOT_DIR}/app/libs"
echo "==> Binding liblantern.aar (${TARGETS}) with static libc++..."
(
  cd "${WORK_DIR}"
  # Match getlantern/lantern Makefile ANDROID_CGO_ENV so libgojni.so never needs libc++_shared.so
  CGO_CFLAGS="-O2 -fstack-protector-strong" \
  CGO_CXXFLAGS="-O2 -fstack-protector-strong" \
  CGO_LDFLAGS="-O2 -static-libstdc++ -Wl,--exclude-libs,libc++_static.a:libc++abi.a" \
  GOOS=android gomobile bind -v \
    -androidapi=23 \
    -target="${TARGETS}" \
    -javapkg="${JAVAPKG}" \
    -tags="${TAGS}" \
    -trimpath \
    -o="${OUTPUT_AAR}" \
    -ldflags="-s -w -buildid= -checklinkname=0 -extldflags=-Wl,-z,max-page-size=${PAGE_SIZE},-z,common-page-size=${PAGE_SIZE}" \
    github.com/sagernet/sing-box/experimental/libbox \
    ./lantern-core/mobile \
    ./lantern-core/utils
)

echo "==> Raw liblantern.aar size:"
ls -lh "${OUTPUT_AAR}"

LLVM_STRIP="$(find "${ANDROID_NDK_HOME:-/nonexistent}" -name llvm-strip -type f 2>/dev/null | head -n 1 || true)"
LLVM_READELF="$(find "${ANDROID_NDK_HOME:-/nonexistent}" -name llvm-readelf -type f 2>/dev/null | head -n 1 || true)"
TMP_AAR_DIR="$(mktemp -d)"
python3 - "${OUTPUT_AAR}" "${TMP_AAR_DIR}" <<'PY'
import sys, zipfile
aar, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(aar, "r") as z:
    z.extractall(out)
PY

# Strip debug info safely & verify every libgojni.so has NO libc++_shared.so dependency!
for so in $(find "${TMP_AAR_DIR}/jni" -name "*.so" -type f | sort); do
  ABI_NAME="$(basename "$(dirname "${so}")")"
  if [[ -n "${LLVM_STRIP}" ]]; then
    BEFORE="$(du -h "${so}" | cut -f1)"
    "${LLVM_STRIP}" --strip-debug "${so}"
    AFTER="$(du -h "${so}" | cut -f1)"
    echo "    stripped ${ABI_NAME}/$(basename "${so}"): ${BEFORE} -> ${AFTER}"
  fi
  if [[ -n "${LLVM_READELF}" ]]; then
    echo "    DT_NEEDED for ${ABI_NAME}/$(basename "${so}"):"
    NEEDED="$("${LLVM_READELF}" -d "${so}" | grep NEEDED || true)"
    echo "${NEEDED}"
    if echo "${NEEDED}" | grep -q "libc++_shared.so"; then
      echo "ERROR: ${ABI_NAME}/$(basename "${so}") still depends on libc++_shared.so!" >&2
      exit 1
    fi
    echo "    LOAD align for ${ABI_NAME}/$(basename "${so}"):"
    "${LLVM_READELF}" -lW "${so}" | grep -E "LOAD.*0x4000|LOAD.*0x1000" | head -n 2 || true
  fi
done

# Repackage deterministically with max DEFLATE compression
python3 - "${OUTPUT_AAR}" "${TMP_AAR_DIR}" <<'PY'
import os, sys, zipfile
aar, src = sys.argv[1], sys.argv[2]
tmp = aar + ".tmp"
with zipfile.ZipFile(tmp, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as z:
    for root, _, files in os.walk(src):
        for fn in sorted(files):
            full = os.path.join(root, fn)
            arc = os.path.relpath(full, src)
            z.write(full, arc)
os.replace(tmp, aar)
PY
rm -rf "${TMP_AAR_DIR}"

echo "==> Final liblantern.aar:"
ls -lh "${OUTPUT_AAR}"
sha256sum "${OUTPUT_AAR}" > "${OUTPUT_AAR}.sha256"
cat "${OUTPUT_AAR}.sha256"
