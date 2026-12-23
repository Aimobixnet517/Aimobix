#!/usr/bin/env bash
# Build the Aether engine from source for the Aimobix APK. Nothing here is prebuilt:
#   libaether.so      <- the Rust engine (Cloudflare WARP over MASQUE/WireGuard), cross-
#                        compiled with cargo-ndk, same recipe the Aether app ships.
#   libc++_shared.so  <- the C++ runtime BoringSSL needs; the engine is an EXECUTABLE,
#                        so it must sit next to libaether.so and be found via LD_LIBRARY_PATH.
# Output: app/build/generated/aimobix-aether/jni/<abi>/{libaether.so,libc++_shared.so}
# The app module picks that directory up through jniLibs.srcDir (see app/build.gradle.kts).
#
# Requires: git, python3, an Android NDK (ANDROID_NDK_HOME or $ANDROID_SDK_ROOT/ndk/*),
#           rustup + cargo (installed on the fly when missing), network access to
#           github.com and crates.io.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# --------------------------------------------------------------------------- pin
# Pinned QW-AI-Code/Aether revision (app + vendored engine source). The daily
# aether-core-bump workflow rewrites ONLY this line when upstream moves forward.
AETHER_REPO="https://github.com/QW-AI-Code/Aether"
AETHER_APP_REF=01c5c93669977f81b589082f3c48169f2d15662d

API=26
OUT="${ROOT}/app/build/generated/aimobix-aether"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

# Fail rather than silently keeping stale artifacts (mirrors prepare-tor-engine.sh).
[[ ! -e "$OUT" ]] || { echo "Aether output already exists at $OUT" >&2; exit 1; }

# --------------------------------------------------------------------------- NDK
# boring-sys (BoringSSL's bindgen) CANNOT build against NDK r30: r30's clang
# rejects the unversioned target triple bindgen passes
# ("sys/cdefs.h: Unversioned target triples are not supported"). Build with an
# older NDK instead — 28.2 first, the same one Gradle uses for the rest of the app.
pick_ndk() {
  local root="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}" d
  for d in "${root}/ndk/28.2.13676358"; do
    [[ -d "${d}" ]] && { echo "${d}"; return 0; }
  done
  for ver in 28 29 27; do
    for d in "${root}/ndk/${ver}".*; do
      [[ -d "${d}" ]] && { echo "${d}"; return 0; }
    done
  done
  for d in "${root}/ndk/"*; do
    [[ -d "${d}" && "${d}" != *"/30."* && "${d}" != *"/31."* ]] && { echo "${d}"; return 0; }
  done
  return 1
}
NDK="${AETHER_NDK_HOME:-}"
if [[ -z "${NDK}" || ! -d "${NDK}" ]]; then
  NDK="$(pick_ndk || true)"
fi
if [[ -z "${NDK}" || ! -d "${NDK}" ]]; then
  if command -v sdkmanager >/dev/null 2>&1; then
    echo "==> no suitable NDK present; installing 28.2.13676358"
    yes | sdkmanager "ndk;28.2.13676358" >/dev/null
    NDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}/ndk/28.2.13676358"
  fi
fi
[[ -n "${NDK}" && -d "${NDK}" ]] || { echo "ERROR: no NDK suitable for boring-sys found (need < r30)" >&2; exit 1; }
HOST_TAG="linux-x86_64"
[[ -d "${NDK}/toolchains/llvm/prebuilt/${HOST_TAG}/bin" ]] || { echo "ERROR: NDK LLVM toolchain missing under ${NDK}" >&2; exit 1; }
echo "==> NDK: ${NDK}"

# --------------------------------------------------------------------------- Rust
if ! command -v cargo >/dev/null 2>&1; then
  echo "==> installing rustup (minimal, stable)"
  curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --profile minimal --default-toolchain stable
  # shellcheck disable=SC1091
  source "${HOME}/.cargo/env"
fi
rustup target add aarch64-linux-android armv7-linux-androideabi >/dev/null
if ! command -v cargo-ndk >/dev/null 2>&1; then
  echo "==> installing cargo-ndk"
  cargo install cargo-ndk --locked
fi

# --------------------------------------------------------------------------- source
echo "==> fetching QW-AI-Code/Aether @ ${AETHER_APP_REF}"
git clone -q "${AETHER_REPO}" "${WORK}/aether"
git -C "${WORK}/aether" checkout -q --detach "${AETHER_APP_REF}"
ENGINE="${WORK}/aether/native/aether"
[[ -f "${ENGINE}/aether/Cargo.toml" ]] || { echo "ERROR: engine crate not found at ${ENGINE}/aether" >&2; exit 1; }

# Upstream's pre-build security bumps for the lockfile (RUSTSEC fixes published
# after the vendored revision). Same script the Aether app runs before compiling.
python3 "${WORK}/aether/scripts/patch-engine-dependencies.py" "${ENGINE}/aether"

# --------------------------------------------------------------------------- build
# The `tor` cargo feature ships the engine's OWN Tor chain modes (--tor / --tor-only):
# the exit-country "Tor" mode carries Tor inside the tunnel, which needs it (+~7 MB
# per ABI). Everything else (MASQUE, wg, gool, mim, noize, fragment, ECH, the psiphon
# chain flags) is always built — Psiphon runs an external psiphon-tunnel-core binary,
# not a cargo feature.
export CARGO_TARGET_DIR="${WORK}/target"
for abi in arm64-v8a armeabi-v7a; do
  echo "==> [aether] cargo build --release for ${abi} (API ${API})"
  (cd "${ENGINE}/aether" && ANDROID_NDK_ROOT="${NDK}" cargo ndk -t "${abi}" --platform "${API}" build --release --locked --features tor)
done

# --------------------------------------------------------------------------- install
mkdir -p "${OUT}"
for pair in "arm64-v8a:aarch64-linux-android:aarch64-linux-android" \
            "armeabi-v7a:armv7-linux-androideabi:arm-linux-androideabi"; do
  abi="${pair%%:*}"; rest="${pair#*:}"; triple="${rest%%:*}"; syslib="${rest##*:}"
  bin="${CARGO_TARGET_DIR}/${triple}/release/aether"
  [[ -x "${bin}" ]] || { echo "ERROR: engine binary missing: ${bin}" >&2; exit 1; }
  mkdir -p "${OUT}/jni/${abi}"
  cp "${bin}" "${OUT}/jni/${abi}/libaether.so"
  cp "${NDK}/toolchains/llvm/prebuilt/${HOST_TAG}/sysroot/usr/lib/${syslib}/libc++_shared.so" \
     "${OUT}/jni/${abi}/libc++_shared.so"
done

# ------------------------------------------------------------------- psiphon helper
# `--psiphon` / `--handshake-via <CC>` spawn psiphon-tunnel-core beside the engine.
# jniLibs only keeps files named lib*.so, hence the lib prefix — the engine searches
# for exactly that name on Android (psiphon.rs binary()). Same pin the Aether app ships.
PSIPHON_REPO="https://github.com/CluvexStudio/psiphon-tunnel-core.git"
PSIPHON_BRANCH="shirokhorshid"
PSIPHON_COMMIT="83aa73b9b982e7421e00117f5b0c5aceb5dda452"
command -v go >/dev/null 2>&1 || { echo "ERROR: go toolchain required to build psiphon-tunnel-core" >&2; exit 1; }
echo "==> fetching psiphon-tunnel-core @ ${PSIPHON_BRANCH} (${PSIPHON_COMMIT})"
git -c core.longpaths=true clone --quiet --depth 50 --branch "${PSIPHON_BRANCH}" \
    "${PSIPHON_REPO}" "${WORK}/psiphon"
git -C "${WORK}/psiphon" checkout --quiet "${PSIPHON_COMMIT}" 2>/dev/null \
    || echo "WARN: pinned psiphon commit is gone; using ${PSIPHON_BRANCH} as it stands"
for pair in "arm64-v8a:arm64:" "armeabi-v7a:arm:7"; do
    abi="${pair%%:*}"; rest="${pair#*:}"; goarch="${rest%%:*}"; goarm="${rest#*:}"
    # android/arm cannot link internally ("requires external (cgo) linking"),
    # so cgo is ON with the NDK clang for every ABI — one uniform path. The
    # external link is also where the 16 KB page-size alignment is forced:
    # CGO_LDFLAGS reaches the same -Wl,-z,max-page-size recipe the lantern and
    # tor builds use, so every PT_LOAD ships 0x4000 on all three ABIs.
    case "${goarch}" in
        arm64) cc_name="aarch64-linux-android${API}-clang" ;;
        arm)   cc_name="armv7a-linux-androideabi${API}-clang" ;;
        *)     echo "ERROR: unknown GOARCH ${goarch}" >&2; exit 1 ;;
    esac
    cc="${NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin/${cc_name}"
    [[ -x "${cc}" ]] || { echo "ERROR: NDK clang not found: ${cc}" >&2; exit 1; }
    echo "==> [psiphon] go build for ${abi} (GOOS=android GOARCH=${goarch} cgo=1)"
    build_env=(CGO_ENABLED=1 GOOS=android GOARCH="${goarch}" GOFLAGS=-mod=vendor
               CC="${cc}"
               CGO_LDFLAGS="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384")
    [[ -n "${goarm}" ]] && build_env+=("GOARM=${goarm}")
    # GOOS=android matters beyond the target: the android linker emits 16 KB
    # PT_LOAD alignment, which 16 KB-page devices (every Android 16 phone) require
    # at INSTALL time — a linux-targeted Go binary ships 4 KB and gets rejected
    # with "App not installed as package appears to be invalid".
    # -checklinkname=0: github.com/wlynxg/anet (the android network probe) pulls
    # net.zoneCache via //go:linkname; Go >= 1.23 rejects such pulls at link time
    # unless the check is off — the linux build never compiled that file, which is
    # why only the android link trips it (CI: "invalid reference to net.zoneCache").
    (cd "${WORK}/psiphon" && env "${build_env[@]}" \
        go build -trimpath -ldflags "-s -w -checklinkname=0" \
        -o "${OUT}/jni/${abi}/libpsiphon-tunnel-core.so" ./ConsoleClient)
done

echo "==> Aether engine artifacts:"
find "${OUT}" -type f -exec ls -lh {} \;
