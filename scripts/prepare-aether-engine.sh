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
NDK="${ANDROID_NDK_HOME:-}"
if [[ -z "${NDK}" || ! -d "${NDK}" ]]; then
  NDK=""
  for d in "${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"/ndk/*; do
    [[ -d "${d}" ]] && NDK="${d}"
  done
fi
[[ -n "${NDK}" && -d "${NDK}" ]] || { echo "ERROR: Android NDK not found (set ANDROID_NDK_HOME)" >&2; exit 1; }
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
# NO cargo features on purpose: the `tor` cargo feature only adds the engine's own
# Tor modes (6-8 MB per ABI) which Aimobix never passes — the Tor method is Aimobix's
# own. Everything else (MASQUE, wg, gool, mim, noize, fragment, ECH) is always built.
export CARGO_TARGET_DIR="${WORK}/target"
for abi in arm64-v8a armeabi-v7a; do
  echo "==> [aether] cargo build --release for ${abi} (API ${API})"
  (cd "${ENGINE}/aether" && ANDROID_NDK_ROOT="${NDK}" cargo ndk -t "${abi}" --platform "${API}" build --release --locked)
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

echo "==> Aether engine artifacts:"
find "${OUT}" -type f -exec ls -lh {} \;
