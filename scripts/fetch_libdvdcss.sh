#!/usr/bin/env bash
# Downloads libdvdcss, generates config.h / version.h for Android with the NDK,
# and checks that its Linux drive code path is the one being built.
set -euo pipefail

VER=1.4.3
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/third_party/libdvdcss"
NDK="${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:-}}"
[ -n "$NDK" ] || { echo "ANDROID_NDK_HOME not set"; exit 1; }
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"

rm -rf "$DEST" && mkdir -p "$ROOT/third_party"
cd "$ROOT/third_party"
curl -fsSL -o dvdcss.tar.bz2 "https://download.videolan.org/pub/libdvdcss/$VER/libdvdcss-$VER.tar.bz2"
tar xjf dvdcss.tar.bz2 && rm dvdcss.tar.bz2
mv "libdvdcss-$VER" libdvdcss
cd libdvdcss

CC="$TC/aarch64-linux-android21-clang" AR="$TC/llvm-ar" RANLIB="$TC/llvm-ranlib" \
  ./configure --host=aarch64-linux-android --disable-doc --disable-shared >/dev/null

echo "== config.h (drive related) =="
grep -E "LINUX|CDROM|DVD_STRUCT" config.h || true
grep -q "HAVE_LINUX_DVD_STRUCT 1" config.h || { echo "Linux DVD ioctl path not detected"; exit 1; }
ls src src/dvdcss

# Sanity check: libdvdcss must route drive access through dvdglue_*.
for f in ioctl device; do
  "$TC/aarch64-linux-android21-clang" -c -w -DHAVE_CONFIG_H -I. -Isrc \
    -include "$ROOT/app/src/main/cpp/dvdglue_pre.h" "src/$f.c" -o "/tmp/$f.o"
done
"$TC/llvm-nm" /tmp/ioctl.o | grep -q dvdglue_ioctl || { echo "ioctl.c does not use ioctl()"; exit 1; }
"$TC/llvm-nm" /tmp/device.o | grep -q dvdglue_read || { echo "device.c does not use read()"; exit 1; }
"$TC/llvm-nm" /tmp/device.o | grep dvdglue_ || true
if "$TC/llvm-nm" -u /tmp/device.o /tmp/ioctl.o | grep -E " (open|open64|read|pread|pread64|lseek|lseek64|ioctl)$"; then
  echo "libdvdcss still calls libc directly for the drive"; exit 1
fi
echo "libdvdcss ready"
