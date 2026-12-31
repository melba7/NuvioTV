#!/bin/bash
# Builds libseekpictures.so for every kind of processor the app has FFmpeg for, into app/src/main/jniLibs.
#   build.sh <folder of the Android NDK> [folder with the FFmpeg source]
# The headers have to be those of the FFmpeg in is.xyz.mpv's library (mpv-android-lib 0.2.2): commit 359c825 of 2026-11-22.
# Without the second argument they are fetched. When that library is updated to another major version of libavcodec, set the
# commit here (its libavutil.so names it: strings libavutil.so | grep git-) and build this again. Until then the app has
# no little pictures, as the versions are compared before use.
set -euo pipefail
COMMIT=359c82515228774eb683dffce9d623b6b4a2fa53
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK="${1:?folder of the Android NDK}"
SOURCE="${2:-}"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
if [[ -z "$SOURCE" ]]; then
  SOURCE="$WORK/ffmpeg"
  git init -q "$SOURCE"
  git -C "$SOURCE" fetch -q --depth 1 --filter=blob:none https://github.com/FFmpeg/FFmpeg.git "$COMMIT"
  git -C "$SOURCE" sparse-checkout set libavutil libavcodec
  git -C "$SOURCE" checkout -q FETCH_HEAD
fi
# What FFmpeg's configure would write; the same on every processor that Android runs on.
mkdir -p "$WORK/include/libavutil"
printf '#define AV_HAVE_BIGENDIAN 0\n#define AV_HAVE_FAST_UNALIGNED 1\n' > "$WORK/include/libavutil/avconfig.h"
BIN="$(echo "$NDK"/toolchains/llvm/prebuilt/*/bin)"
build() {
  local abi="$1" target="$2"
  shift 2
  local out="$HERE/../../app/src/main/jniLibs/$abi"
  mkdir -p "$out"
  "$BIN/clang" --target="$target" -std=c11 -D_GNU_SOURCE -O3 -ffast-math -fvisibility=hidden -Wall -Wextra -Werror "$@" \
    -I"$WORK/include" -I"$SOURCE" -shared -fPIC -Wl,-z,max-page-size=16384 -Wl,--build-id=none -Wl,-s \
    -Wl,-soname,libseekpictures.so -o "$out/libseekpictures.so" "$HERE/seekpictures.c" -ldl -lm
  ls -l "$out/libseekpictures.so"
}
build armeabi-v7a armv7a-linux-androideabi24 -mfpu=neon -mtune=cortex-a73
build arm64-v8a aarch64-linux-android24
build x86_64 x86_64-linux-android24
