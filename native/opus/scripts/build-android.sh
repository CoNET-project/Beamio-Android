#!/bin/bash
# Entry: build libbeamio_opus.so for arm64-v8a / armeabi-v7a / x86_64.
# Required env:
#   ANDROID_SDK_ROOT or ANDROID_HOME — SDK root (cmake/3.22.1/bin/ninja + ndk/)
#   BEAMIO_OPUS_TARBALL_CACHE or OPUS_TARBALL — path to opus-1.6.1.tar.gz
#     (if unset, downloads from downloads.xiph.org into native/opus/.cache and verifies sha)
# Optional: ANDROID_NDK_ROOT (must be NDK 27.3.13750724), OPUS_EXTRACT_DIR, OPUS_OUT_DIR, OPUS_BUILD_DIR
# Preflight: cmakeOptions + tarball sha + in-repo opus-params.json sha (see preflight-checks.sh).
# First-build protocol: commit recipe, then `bash native/opus/scripts/build-android.sh`.
set -euo pipefail

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname "$0")" && pwd)
OPUS_DIR=$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)
REPO_ROOT=$(CDPATH= cd -- "$OPUS_DIR/../.." && pwd)
EXPECTED_PIN_FILE="$OPUS_DIR/expected-libbeamio-opus.sha256"
REQUIRED_NDK=27.3.13750724
REQUIRED_CMAKE=3.22.1
REQUIRED_NINJA=1.10.2
EXPECTED_TARBALL_SHA=6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1
LOCKED_SOURCE_DATE_EPOCH=1768348800
LOCKED_ANDROID_API=24

# Locked recipe values: external overrides with a different value fail (no silent overwrite).
if [[ -n "${SOURCE_DATE_EPOCH:-}" && "$SOURCE_DATE_EPOCH" != "$LOCKED_SOURCE_DATE_EPOCH" ]]; then
  echo "BUILD_FAIL SOURCE_DATE_EPOCH=$SOURCE_DATE_EPOCH want=$LOCKED_SOURCE_DATE_EPOCH" >&2
  exit 1
fi
SOURCE_DATE_EPOCH=$LOCKED_SOURCE_DATE_EPOCH
export SOURCE_DATE_EPOCH

if [[ -n "${ANDROID_API:-}" && "$ANDROID_API" != "$LOCKED_ANDROID_API" ]]; then
  echo "BUILD_FAIL ANDROID_API=$ANDROID_API want=$LOCKED_ANDROID_API" >&2
  exit 1
fi
ANDROID_API=$LOCKED_ANDROID_API

# --- SDK root ---
if [[ -z "${ANDROID_SDK_ROOT:-}" ]]; then
  if [[ -n "${ANDROID_HOME:-}" ]]; then
    ANDROID_SDK_ROOT=$ANDROID_HOME
  fi
fi
if [[ -z "${ANDROID_SDK_ROOT:-}" || ! -d "$ANDROID_SDK_ROOT" ]]; then
  echo "BUILD_FAIL ANDROID_SDK_ROOT or ANDROID_HOME required" >&2
  exit 1
fi
echo "SDK_OK $ANDROID_SDK_ROOT"

# --- NDK ---
if [[ -z "${ANDROID_NDK_ROOT:-}" ]]; then
  if [[ -d "$ANDROID_SDK_ROOT/ndk/$REQUIRED_NDK" ]]; then
    ANDROID_NDK_ROOT="$ANDROID_SDK_ROOT/ndk/$REQUIRED_NDK"
  fi
fi
if [[ -z "${ANDROID_NDK_ROOT:-}" || ! -d "$ANDROID_NDK_ROOT" ]]; then
  echo "BUILD_FAIL ANDROID_NDK_ROOT missing (need NDK $REQUIRED_NDK under \$ANDROID_SDK_ROOT/ndk/)" >&2
  exit 1
fi
NDK_VER=$(grep -E '^Pkg\.Revision[[:space:]]*=' "$ANDROID_NDK_ROOT/source.properties" 2>/dev/null | sed 's/^[^=]*=[[:space:]]*//' | tr -d '\r' || true)
if [[ "$NDK_VER" != "$REQUIRED_NDK" ]]; then
  echo "BUILD_FAIL NDK Pkg.Revision=$NDK_VER want=$REQUIRED_NDK at $ANDROID_NDK_ROOT" >&2
  exit 1
fi
echo "NDK_OK $ANDROID_NDK_ROOT ($NDK_VER)"

# --- Pinned cmake + ninja (absolute paths under SDK; no PATH cmake) ---
CMAKE_BIN="$ANDROID_SDK_ROOT/cmake/$REQUIRED_CMAKE/bin/cmake"
NINJA_BIN="$ANDROID_SDK_ROOT/cmake/$REQUIRED_CMAKE/bin/ninja"
if [[ ! -x "$CMAKE_BIN" ]]; then
  echo "BUILD_FAIL missing pinned cmake at $CMAKE_BIN (need cmake $REQUIRED_CMAKE)" >&2
  exit 1
fi
if [[ ! -x "$NINJA_BIN" ]]; then
  echo "BUILD_FAIL missing pinned ninja at $NINJA_BIN (need cmake $REQUIRED_CMAKE / ninja $REQUIRED_NINJA)" >&2
  exit 1
fi
CMAKE_VER_LINE=$("$CMAKE_BIN" --version | head -n1 | tr -d '\r')
case "$CMAKE_VER_LINE" in
  *" $REQUIRED_CMAKE"*|*"version $REQUIRED_CMAKE"*) ;;
  *)
    echo "BUILD_FAIL cmake version line='$CMAKE_VER_LINE' want=$REQUIRED_CMAKE at $CMAKE_BIN" >&2
    exit 1
    ;;
esac
NINJA_VER=$("$NINJA_BIN" --version | head -n1 | tr -d '\r')
if [[ "$NINJA_VER" != "$REQUIRED_NINJA" ]]; then
  echo "BUILD_FAIL ninja version=$NINJA_VER want=$REQUIRED_NINJA at $NINJA_BIN" >&2
  exit 1
fi
CMAKE_GENERATOR=Ninja
export CMAKE_MAKE_PROGRAM="$NINJA_BIN"
echo "CMAKE_OK $CMAKE_BIN ($CMAKE_VER_LINE)"
echo "NINJA_OK $NINJA_BIN ($NINJA_VER)"
echo "CMAKE_GENERATOR=$CMAKE_GENERATOR"

# --- Resolve / fetch tarball ---
resolve_tarball() {
  if [[ -n "${OPUS_TARBALL:-}" && -f "${OPUS_TARBALL}" ]]; then
    printf '%s\n' "$OPUS_TARBALL"
    return 0
  fi
  if [[ -n "${BEAMIO_OPUS_TARBALL_CACHE:-}" && -f "${BEAMIO_OPUS_TARBALL_CACHE}" ]]; then
    printf '%s\n' "$BEAMIO_OPUS_TARBALL_CACHE"
    return 0
  fi
  if [[ -n "${OPUS_TARBALL_CACHE:-}" && -f "${OPUS_TARBALL_CACHE}" ]]; then
    printf '%s\n' "$OPUS_TARBALL_CACHE"
    return 0
  fi
  local cache_dir="$OPUS_DIR/.cache"
  local dest="$cache_dir/opus-1.6.1.tar.gz"
  mkdir -p "$cache_dir"
  if [[ -f "$dest" ]]; then
    local got
    got=$(python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$dest")
    if [[ "$got" == "$EXPECTED_TARBALL_SHA" ]]; then
      printf '%s\n' "$dest"
      return 0
    fi
    echo "BUILD_WARN cached tarball sha mismatch; re-downloading" >&2
  fi
  local url="https://downloads.xiph.org/releases/opus/opus-1.6.1.tar.gz"
  echo "Downloading $url -> $dest" >&2
  if command -v curl >/dev/null 2>&1; then
    curl -fsSL -o "$dest" "$url"
  elif command -v wget >/dev/null 2>&1; then
    wget -q -O "$dest" "$url"
  else
    echo "BUILD_FAIL set BEAMIO_OPUS_TARBALL_CACHE to a verified opus-1.6.1.tar.gz (curl/wget unavailable)" >&2
    exit 1
  fi
  local got
  got=$(python3 -c 'import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],"rb").read()).hexdigest())' "$dest")
  if [[ "$got" != "$EXPECTED_TARBALL_SHA" ]]; then
    echo "BUILD_FAIL downloaded tarball sha256=$got want=$EXPECTED_TARBALL_SHA" >&2
    exit 1
  fi
  printf '%s\n' "$dest"
}

TARBALL=$(resolve_tarball)
export OPUS_TARBALL="$TARBALL"
echo "TARBALL_OK $TARBALL"

# --- Preflight ---
bash "$SCRIPT_DIR/preflight-checks.sh"

# --- Extract tarball (always clean extract from verified tarball) ---
CACHE_DIR=${OPUS_EXTRACT_DIR:-"$OPUS_DIR/.cache"}
mkdir -p "$CACHE_DIR"
OPUS_ROOT="$CACHE_DIR/opus-1.6.1"
rm -rf "$OPUS_ROOT"
echo "Extracting $TARBALL -> $CACHE_DIR"
tar -xzf "$TARBALL" -C "$CACHE_DIR"
if [[ ! -f "$OPUS_ROOT/CMakeLists.txt" ]]; then
  echo "BUILD_FAIL extract did not produce $OPUS_ROOT/CMakeLists.txt" >&2
  exit 1
fi
echo "OPUS_ROOT=$OPUS_ROOT"

OUT_DIR=${OPUS_OUT_DIR:-"$OPUS_DIR/out"}
mkdir -p "$OUT_DIR"
BUILD_ROOT=${OPUS_BUILD_DIR:-"$OPUS_DIR/.build"}
mkdir -p "$BUILD_ROOT"

HOST_TAG=darwin-x86_64
if [[ "$(uname -s)" == "Linux" ]]; then
  HOST_TAG=linux-x86_64
fi
TOOLCHAIN="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake"
if [[ ! -f "$TOOLCHAIN" ]]; then
  echo "BUILD_FAIL missing $TOOLCHAIN" >&2
  exit 1
fi

HOST_PREBUILT="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG"
EXPECTED_STRIP="$HOST_PREBUILT/bin/llvm-strip"
EXPECTED_OBJCOPY="$HOST_PREBUILT/bin/llvm-objcopy"
if [[ -n "${STRIP_BIN:-}" && "$STRIP_BIN" != "$EXPECTED_STRIP" ]]; then
  echo "BUILD_FAIL STRIP_BIN=$STRIP_BIN want=$EXPECTED_STRIP" >&2
  exit 1
fi
if [[ -n "${OBJCOPY_BIN:-}" && "$OBJCOPY_BIN" != "$EXPECTED_OBJCOPY" ]]; then
  echo "BUILD_FAIL OBJCOPY_BIN=$OBJCOPY_BIN want=$EXPECTED_OBJCOPY" >&2
  exit 1
fi
STRIP_BIN=$EXPECTED_STRIP
OBJCOPY_BIN=$EXPECTED_OBJCOPY
if [[ ! -x "$STRIP_BIN" ]]; then
  echo "BUILD_FAIL missing llvm-strip at $STRIP_BIN" >&2
  exit 1
fi
if [[ ! -x "$OBJCOPY_BIN" ]]; then
  echo "BUILD_FAIL missing llvm-objcopy at $OBJCOPY_BIN" >&2
  exit 1
fi
echo "STRIP_OK $STRIP_BIN"
echo "OBJCOPY_OK $OBJCOPY_BIN"

build_abi() {
  local abi=$1
  local api=$2
  local build_dir="$BUILD_ROOT/$abi"
  rm -rf "$build_dir"
  mkdir -p "$build_dir"
  echo "=== cmake $abi (API $api) ==="
  local cmake_args=(
    -S "$OPUS_DIR" -B "$build_dir"
    -G "$CMAKE_GENERATOR"
    -DCMAKE_MAKE_PROGRAM="$CMAKE_MAKE_PROGRAM"
    -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN"
    -DANDROID_ABI="$abi"
    -DANDROID_PLATFORM="android-$api"
    -DANDROID_NDK="$ANDROID_NDK_ROOT"
    -DANDROID_STL=c++_static
    -DCMAKE_BUILD_TYPE=Release
    -DOPUS_ROOT="$OPUS_ROOT"
    -DBEAMIO_OPUS_BUILD_SHARED=ON
    -DBEAMIO_OPUS_BUILD_SMOKE=OFF
    -DBEAMIO_OPUS_DETERMINISTIC=ON
    -DBEAMIO_OPUS_FIXED_POINT=ON
  )
  "$CMAKE_BIN" "${cmake_args[@]}"
  echo "=== build $abi ==="
  "$CMAKE_BIN" --build "$build_dir" --parallel
  local so_raw="$build_dir/libbeamio_opus.so"
  if [[ ! -f "$so_raw" ]]; then
    echo "BUILD_FAIL missing $so_raw" >&2
    exit 1
  fi
  # Post-link: llvm-strip --strip-debug, then llvm-objcopy --remove-section=.comment
  local so_tmp="$build_dir/libbeamio_opus.so.stripped"
  local so_out="$OUT_DIR/libbeamio_opus-$abi.so"
  "$STRIP_BIN" --strip-debug -o "$so_tmp" "$so_raw"
  "$OBJCOPY_BIN" --remove-section=.comment "$so_tmp" "$so_out"
  shasum -a 256 "$so_out"
  # Align check: PT_LOAD segments only; minimum p_align must be >= 0x4000
  python3 - "$OUT_DIR/libbeamio_opus-$abi.so" <<'PY'
import struct, sys
path = sys.argv[1]
data = open(path, "rb").read()
if data[:4] != b"\x7fELF":
    print("ALIGN_FAIL not ELF", path); sys.exit(5)
ei_class = data[4]
if ei_class not in (1, 2):
    print("ALIGN_FAIL unsupported ELF ei_class=%s %s" % (ei_class, path)); sys.exit(7)
if data[5] != 1:
    print("ALIGN_FAIL unsupported ELF data encoding=%s (little-endian required) %s" % (data[5], path)); sys.exit(8)
if ei_class == 2:  # ELF64
    e_phoff = struct.unpack_from("<Q", data, 32)[0]
    e_phentsize = struct.unpack_from("<H", data, 54)[0]
    e_phnum = struct.unpack_from("<H", data, 56)[0]
    p_align_off = 48
    unpack_align = "<Q"
else:
    e_phoff = struct.unpack_from("<I", data, 28)[0]
    e_phentsize = struct.unpack_from("<H", data, 42)[0]
    e_phnum = struct.unpack_from("<H", data, 44)[0]
    p_align_off = 28
    unpack_align = "<I"
min_align = None
for i in range(e_phnum):
    off = e_phoff + i * e_phentsize
    p_type = struct.unpack_from("<I", data, off)[0]
    if p_type != 1:  # PT_LOAD only
        continue
    align = struct.unpack_from(unpack_align, data, off + p_align_off)[0]
    if min_align is None or align < min_align:
        min_align = align
need = 0x4000
if min_align is None or min_align < need:
    print("ALIGN_FAIL min_PT_LOAD_p_align=%s need=0x%x %s" % (
        ("none" if min_align is None else hex(min_align)), need, path))
    sys.exit(6)
print("ALIGN_OK min_PT_LOAD_p_align=0x%x %s" % (min_align, path))
PY
}

build_abi arm64-v8a "$ANDROID_API"
build_abi armeabi-v7a "$ANDROID_API"
build_abi x86_64 "$ANDROID_API"

echo "=== compare to expected pins / jniLibs ==="
python3 - "$EXPECTED_PIN_FILE" "$OUT_DIR" "$REPO_ROOT" <<'PY'
import hashlib, os, sys
pin_file, out_dir, repo = sys.argv[1:4]
pins = {}
for line in open(pin_file, encoding="utf-8"):
    line = line.strip()
    if not line or line.startswith("#"):
        continue
    digest, path = line.split(None, 1)
    pins[path.strip()] = digest.lower()
abi_map = {
    "arm64-v8a": "libbeamio_opus-arm64-v8a.so",
    "armeabi-v7a": "libbeamio_opus-armeabi-v7a.so",
    "x86_64": "libbeamio_opus-x86_64.so",
}
all_match = True
for abi, out_name in abi_map.items():
    rel = "app/src/main/jniLibs/%s/libbeamio_opus.so" % abi
    want = pins.get(rel)
    built = os.path.join(out_dir, out_name)
    got = hashlib.sha256(open(built, "rb").read()).hexdigest()
    jni = os.path.join(repo, rel)
    jni_sha = hashlib.sha256(open(jni, "rb").read()).hexdigest() if os.path.isfile(jni) else None
    print("ABI %s built=%s pin=%s jniLibs=%s" % (abi, got, want, jni_sha))
    # Missing pin for a built ABI is a hard failure.
    if not want or got != want:
        if not want:
            print("BYTE_MISMATCH pin table missing ABI entry: %s" % rel)
        else:
            print("BYTE_MISMATCH vs pin table: %s" % rel)
        all_match = False
    if jni_sha and got != jni_sha:
        print("BYTE_MISMATCH vs jniLibs: %s" % rel)
        all_match = False
if all_match:
    print("BYTE_IDENTICAL_OK")
    sys.exit(0)
print("BYTE_MISMATCH_STOP (do not replace jniLibs; report STOP)")
sys.exit(7)
PY

echo "BUILD_DONE out=$OUT_DIR"
