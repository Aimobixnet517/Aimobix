#!/usr/bin/env bash
# Builds the official Lantern core AAR (liblantern.aar) from getlantern/lantern using gomobile.
# Output: app/libs/liblantern.aar
#
# Requirements:
#   - Go (version auto-detected from upstream getlantern/lantern go.mod)
#   - Android SDK + NDK (ANDROID_HOME / ANDROID_NDK_HOME set)
#   - git, python3
#
# Usage:
#   ./scripts/build-lantern-aar.sh [optional-git-ref]
#
# NOTE: Builds arm64-v8a and armeabi-v7a with 16 KB page-size alignment for Android 15+.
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

go install "golang.org/x/mobile/cmd/gomobile@${GOMOBILE_VER}"
gomobile init
go install "golang.org/x/mobile/cmd/gobind@${GOMOBILE_VER}"

mkdir -p "${ROOT_DIR}/app/libs"
echo "==> Binding liblantern.aar (${TARGETS})..."
(
  cd "${WORK_DIR}"
  GOOS=android gomobile bind -v \
    -androidapi=24 \
    -target="${TARGETS}" \
    -javapkg="${JAVAPKG}" \
    -tags="${TAGS}" \
    -trimpath \
    -o="${OUTPUT_AAR}" \
    -ldflags="-s -w -checklinkname=0 -extldflags=-Wl,-z,max-page-size=${PAGE_SIZE},-z,common-page-size=${PAGE_SIZE}" \
    github.com/sagernet/sing-box/experimental/libbox \
    ./lantern-core/mobile \
    ./lantern-core/utils
)

echo "==> Built ${OUTPUT_AAR}"
sha256sum "${OUTPUT_AAR}" > "${OUTPUT_AAR}.sha256"
cat "${OUTPUT_AAR}.sha256"
