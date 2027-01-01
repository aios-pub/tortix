#!/usr/bin/env bash
# Build proot (Termux's Android fork) and its loader with the Android NDK.
#
# proot is linked statically against talloc and dynamically against bionic only, so
# the result runs on any arm64 Android device.
#
# Two files come out: proot itself (libproot.so) and the small loader it execs for
# every traced process (libproot_loader.so). The proot binary also embeds a copy of
# the loader (the upstream default): the host app points proot at the standalone file
# through PROOT_LOADER when it is present, and otherwise proot extracts the embedded
# copy into PROOT_TMP_DIR, which targetSdk 28 still allows to be executed.
#
# Usage: runtime/proot/build.sh [--install]
#   --install   also copy the results into android/app/src/main/jniLibs/arm64-v8a/
# Env:   NDK         Android NDK directory (default: newest under ~/Android/Sdk/ndk)
#        ANDROID_API minimum API to build for (default 28 = the app's minSdk)
# Out:   runtime/proot/out/libproot.so, runtime/proot/out/libproot_loader.so
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
INSTALL=0
[[ "${1:-}" == "--install" ]] && INSTALL=1

NDK="${NDK:-$(ls -d "${ANDROID_HOME:-$HOME/Android/Sdk}"/ndk/* 2>/dev/null | sort -V | tail -1)}"
if [[ -z "${NDK:-}" || ! -d "$NDK" ]]; then
  echo "error: Android NDK not found; set NDK=/path/to/ndk" >&2
  exit 1
fi
ANDROID_API="${ANDROID_API:-28}"
# The NDK only ships an x86_64 toolchain for macOS; it runs under Rosetta 2 as well.
# The NDK ships exactly one prebuilt host directory (darwin-x86_64 on macOS,
# linux-x86_64 or linux-arm64 on Linux hosts) — use whichever exists.
HOST_TAG="$(ls "$NDK/toolchains/llvm/prebuilt/" | head -1)"
TC="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
CC="$TC/aarch64-linux-android${ANDROID_API}-clang"
for tool in "$CC" "$TC/llvm-strip" "$TC/llvm-objcopy" "$TC/llvm-objdump" "$TC/llvm-readelf" "$TC/llvm-ar"; do
  [[ -x "$tool" ]] || { echo "error: missing tool $tool" >&2; exit 1; }
done

# Pinned sources, same versions as Termux's packages (termux-packages/packages/proot
# and packages/libtalloc), with the checksums from their recipes.
PROOT_VERSION="5.1.107.106"
PROOT_URL="https://github.com/termux/proot/archive/v${PROOT_VERSION}.zip"
PROOT_SHA256="e2c0731f03a8b8812217dd51a08e3cb88586ce96d461d1fd2789050509403cda"
TALLOC_VERSION="2.6.0"
TALLOC_URL="https://www.samba.org/ftp/talloc/talloc-${TALLOC_VERSION}.tar.gz"
TALLOC_SHA256="26e4cfaaf37ef924b453079fcc08ef5deb612caf6579b11fe29ebedd6f60d93d"

SRC="$HERE/.src"      # downloaded and unpacked sources (git-ignored)
BUILD="$HERE/.build"  # intermediate objects
OUT="$HERE/out"
mkdir -p "$SRC" "$BUILD/lib" "$OUT"

fetch() { # fetch <url> <sha256> <dest>
  local url="$1" sha="$2" dest="$3"
  if [[ ! -f "$dest" ]]; then
    echo ">> downloading $(basename "$dest")"
    curl -fsSL --retry 5 --retry-all-errors --connect-timeout 20 --max-time 600 -o "$dest.part" "$url"
    mv "$dest.part" "$dest"
  fi
  local actual
  actual="$(shasum -a 256 "$dest" | cut -d' ' -f1)"
  if [[ "$actual" != "$sha" ]]; then
    echo "error: checksum mismatch for $dest ($actual)" >&2
    exit 1
  fi
}

echo ">> proot $PROOT_VERSION, talloc $TALLOC_VERSION, NDK $(basename "$NDK"), API $ANDROID_API"
fetch "$PROOT_URL" "$PROOT_SHA256" "$SRC/proot.zip"
fetch "$TALLOC_URL" "$TALLOC_SHA256" "$SRC/talloc.tar.gz"

if [[ ! -d "$SRC/talloc-$TALLOC_VERSION" ]]; then
  tar -xzf "$SRC/talloc.tar.gz" -C "$SRC"
fi
if [[ ! -d "$SRC/proot-$PROOT_VERSION" ]]; then
  unzip -q "$SRC/proot.zip" -d "$SRC"
fi
TALLOC="$SRC/talloc-$TALLOC_VERSION"
PROOT="$SRC/proot-$PROOT_VERSION"

echo ">> building libtalloc.a (static)"
"$CC" -O2 -fPIC -D_GNU_SOURCE -D_FILE_OFFSET_BITS=64 \
  -Wall -Wno-unused-parameter -Wno-unused-function \
  -I"$HERE/talloc-compat" -I"$TALLOC" \
  -c "$TALLOC/talloc.c" -o "$BUILD/talloc.o"
"$CC" -O2 -fPIC -I"$HERE/talloc-compat" -c "$HERE/talloc-compat/replace.c" -o "$BUILD/replace.o"
"$TC/llvm-ar" rcs "$BUILD/lib/libtalloc.a" "$BUILD/talloc.o" "$BUILD/replace.o"

echo ">> building proot and its loader"
# Variables taken from the environment replace the makefile's own "+=" flags, so the
# flags the makefile would add are repeated here. talloc is linked from the static
# library instead of -ltalloc. The makefile also calls a plain "readelf", hence the
# shim directory on PATH. `loader/loader` is requested explicitly so the file survives
# as an output next to the embedded copy.
mkdir -p "$BUILD/bin"
ln -sf "$TC/llvm-readelf" "$BUILD/bin/readelf"
PATH="$BUILD/bin:$PATH" make -C "$PROOT/src" -j"$(sysctl -n hw_ncpu 2>/dev/null || sysctl -n hw.ncpu || echo 4)" \
  CC="$CC" LD="$CC" \
  STRIP="$TC/llvm-strip" OBJCOPY="$TC/llvm-objcopy" OBJDUMP="$TC/llvm-objdump" \
  CPPFLAGS="-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -I. -I./ -DARG_MAX=131072 -DVERSION=\\\"$PROOT_VERSION\\\" -I$TALLOC" \
  LDFLAGS="$BUILD/lib/libtalloc.a -Wl,-z,noexecstack -Wl,--build-id=none" \
  proot loader/loader >/dev/null

install -m 755 "$PROOT/src/proot" "$OUT/libproot.so"
install -m 755 "$PROOT/src/loader/loader" "$OUT/libproot_loader.so"
"$TC/llvm-strip" "$OUT/libproot.so" "$OUT/libproot_loader.so"

echo ">> results"
for f in "$OUT/libproot.so" "$OUT/libproot_loader.so"; do
  printf '   %s  %s bytes\n' "$(basename "$f")" "$(stat -f %z "$f")"
  printf '      %s\n' "$("$TC/llvm-readelf" -d "$f" | grep -E 'NEEDED|SONAME' | xargs || echo 'static (no NEEDED)')"
done
if "$TC/llvm-readelf" -d "$OUT/libproot.so" | grep NEEDED | grep -v -E 'libc\.so|libdl\.so|liblog\.so|libm\.so'; then
  echo "error: unexpected shared library dependency" >&2
  exit 1
fi
# Count instead of grep -q: with pipefail, grep -q closing the pipe early would turn
# the check into a false failure.
loader_env_refs=$("$TC/llvm-strings" "$OUT/libproot.so" | grep -c 'PROOT_LOADER')
if [[ "$loader_env_refs" -eq 0 ]]; then
  echo "error: this proot build does not honour PROOT_LOADER" >&2
  exit 1
fi

if [[ "$INSTALL" == 1 ]]; then
  DEST="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
  mkdir -p "$DEST"
  install -m 755 "$OUT/libproot.so" "$OUT/libproot_loader.so" "$DEST/"
  echo ">> installed into android/app/src/main/jniLibs/arm64-v8a"
fi
