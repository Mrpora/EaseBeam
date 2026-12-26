#!/usr/bin/env bash
# EaseBeam 解码包 FFmpeg + native bridge 可复现构建脚本（M11 / LGPL 合规交付物）
#
# 用法：
#   ANDROID_NDK_ROOT=/path/to/android-ndk-r27 ./codec/ffmpeg/build.sh
#   ABIS="armeabi-v7a x86" ANDROID_NDK_ROOT=... ./codec/ffmpeg/build.sh
#
# 产物：
#   codec/out/<abi>/{libavutil,libswresample,libavcodec,libavformat,libeasebeam_codec}.so
# 打包为独立解码包 APK：
#   ./gradlew :codecpack:assembleRelease
#
# 许可证：FFmpeg 以 LGPL-2.1-or-later 动态链接使用，构建配置禁用 GPL/非自由组件
# （--disable-gpl --disable-nonfree）。本方对 FFmpeg 的最小修改见 patches/。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CODEC_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
ROOT="$(cd "$CODEC_DIR/.." && pwd)"

FFMPEG_VERSION="4.4.5"
FFMPEG_URL="https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz"
FFMPEG_SHA256="f9514e0d3515aee5a271283df71636e1d1ff7274b15853bcd84e144be416ab07"

ANDROID_NDK_ROOT="${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-}}"
if [ -z "$ANDROID_NDK_ROOT" ]; then
  echo "ERROR: 请设置 ANDROID_NDK_ROOT（NDK 27.0.12077973 已验证）" >&2
  exit 1
fi
API="${API:-21}"
ABIS="${ABIS:-armeabi-v7a x86}"
JOBS="${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 4)}"
BUILD_DIR="${BUILD_DIR:-$SCRIPT_DIR/.build}"

case "$(uname -s)" in
  Linux)  HOST_TAG="linux-x86_64" ;;
  Darwin) HOST_TAG="darwin-x86_64" ;;
  MINGW*|MSYS*|CYGWIN*) HOST_TAG="windows-x86_64" ;;
  *) echo "ERROR: 不支持的宿主平台 $(uname -s)" >&2; exit 1 ;;
esac
TOOLCHAIN="$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/$HOST_TAG"
BIN="$TOOLCHAIN/bin"
SYSROOT="$TOOLCHAIN/sysroot"

fetch_ffmpeg() {
  mkdir -p "$BUILD_DIR"
  local tar="$BUILD_DIR/ffmpeg-${FFMPEG_VERSION}.tar.xz"
  if [ ! -f "$tar" ]; then
    echo "==> 下载 FFmpeg ${FFMPEG_VERSION}"
    curl -fL "$FFMPEG_URL" -o "$tar"
  fi
  echo "==> 校验 FFmpeg 源码 sha256"
  if command -v sha256sum >/dev/null 2>&1; then
    echo "$FFMPEG_SHA256  $tar" | sha256sum -c -
  else
    echo "$FFMPEG_SHA256  $tar" | shasum -a 256 -c -
  fi
}

build_abi() {
  local abi="$1"
  local src="$BUILD_DIR/ffmpeg-${FFMPEG_VERSION}-${abi}"
  local prefix="$BUILD_DIR/out-${abi}"

  echo "==> [$abi] 解压 + 应用补丁"
  rm -rf "$src"
  mkdir -p "$src"
  tar -xJf "$BUILD_DIR/ffmpeg-${FFMPEG_VERSION}.tar.xz" -C "$src" --strip-components=1
  for p in "$SCRIPT_DIR"/patches/*.patch; do
    [ -f "$p" ] || continue
    (cd "$src" && patch -p1 < "$p")
  done

  local arch cpu extra=()
  local cc
  case "$abi" in
    arm64-v8a)
      arch=aarch64; cpu=armv8-a
      extra=(--enable-neon)
      cc="$BIN/aarch64-linux-android${API}-clang"
      ;;
    armeabi-v7a)
      arch=arm; cpu=armv7-a
      extra=(--enable-neon)
      cc="$BIN/armv7a-linux-androideabi${API}-clang"
      ;;
    x86_64)
      arch=x86_64; cpu=x86-64
      extra=()
      cc="$BIN/x86_64-linux-android${API}-clang"
      ;;
    x86)
      arch=x86; cpu=i686
      # x86 32 位内联汇编在此 NDK/FFmpeg 组合下链接失败（lpc_compute_autocorr_sse2），
      # 仅作模拟器自测用，关闭汇编不影响功能。
      extra=(--disable-asm)
      cc="$BIN/i686-linux-android${API}-clang"
      ;;
    *) echo "ERROR: 未支持的 ABI $abi" >&2; exit 1 ;;
  esac

  echo "==> [$abi] configure"
  (cd "$src" && ./configure \
    --prefix="$prefix" \
    --target-os=android --arch="$arch" --cpu="$cpu" --enable-cross-compile \
    "${extra[@]}" \
    --sysroot="$SYSROOT" \
    --cc="$cc" --cxx="${cc}++" \
    --ar="$BIN/llvm-ar" --ranlib="$BIN/llvm-ranlib" --nm="$BIN/llvm-nm" --strip="$BIN/llvm-strip" \
    --extra-cflags="-O2 -fPIC -DANDROID -fstack-protector-strong -D_FORTIFY_SOURCE=2" \
    --extra-ldflags="-Wl,-z,relro,-z,now" \
    --enable-shared --disable-static --disable-programs --disable-doc \
    --disable-avdevice --disable-avfilter --disable-swscale --disable-network \
    --disable-gpl --disable-nonfree --disable-everything \
    --enable-encoder=aac \
    --enable-decoder='dca,ac3,eac3,mlp,truehd,aac,alac,flac,opus,vorbis,mp3,mp2,mp1,wmav1,wmav2,wmapro,wmalossless,ape,wavpack,tta,amrnb,amrwb,adpcm_ima_wav,adpcm_ms,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,pcm_s16be,pcm_s24be,pcm_s32be,pcm_u8,pcm_mulaw,pcm_alaw,pcm_dvd,pcm_bluray' \
    --enable-demuxer='matroska,mov,mpegts,mpegps,avi,flv,ogg,flac,wav,mp3,asf,ape,wv,tta,amr' \
    --enable-muxer=matroska \
    --enable-parser='aac,aac_latm,ac3,dca,mlp,mpegaudio,flac,opus,vorbis' \
    --disable-iconv --disable-xlib --disable-sdl2)

  echo "==> [$abi] make (+$JOBS)"
  (cd "$src" && make -j"$JOBS" && make install)

  local out="$CODEC_DIR/out/$abi"
  mkdir -p "$out"
  for lib in libavutil.so libswresample.so libavcodec.so libavformat.so; do
    cp "$prefix/lib/$lib" "$out/$lib"
    "$BIN/llvm-strip" --strip-unneeded "$out/$lib"
  done

  echo "==> [$abi] 编译 native bridge"
  local bridge_target
  case "$abi" in
    arm64-v8a) bridge_target="aarch64-linux-android${API}" ;;
    armeabi-v7a) bridge_target="armv7a-linux-androideabi${API}" ;;
    x86_64) bridge_target="x86_64-linux-android${API}" ;;
    x86) bridge_target="i686-linux-android${API}" ;;
  esac
  "$BIN/clang" --target="$bridge_target" -shared -fPIC -O2 \
    -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
    -Wl,-z,relro,-z,now -Wl,-soname,libeasebeam_codec.so \
    -I"$src" -I"$out" \
    "$CODEC_DIR/bridge/easebeam_codec.c" \
    -L"$out" -lavformat -lavcodec -lswresample -lavutil -llog -lm \
    -o "$out/libeasebeam_codec.so"
  "$BIN/llvm-strip" --strip-unneeded "$out/libeasebeam_codec.so"

  echo "==> [$abi] 完成：$out"
}

fetch_ffmpeg
for abi in $ABIS; do
  build_abi "$abi"
done
echo "全部完成。打包解码包 APK: ./gradlew :codecpack:assembleRelease"
