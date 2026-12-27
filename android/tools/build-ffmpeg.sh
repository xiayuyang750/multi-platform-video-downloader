#!/usr/bin/env bash
# 交叉编译 Android 版 ffmpeg（arm64-v8a / armeabi-v7a），供 yt-dlp 合流与实况抽帧 / 转 GIF 使用。
#
# v2.2.2 瘦身 + 32 位兼容：
#   1) 改为最小化构建（--disable-everything + 按需启用组件）。原来整包构建产出的
#      libffmpeg.so 有 14.6 MB，占 APK 一半；实际用到的只有：
#        - 音视频合流：mov/matroska/flv/mpegts 等解复用 + mp4/mov/ipod 封装（-c copy，不解码）
#        - 封面抽帧：h264/hevc/vp9/... 解码 → mjpeg 编码 → 单帧图片输出
#        - X 动图转 GIF：h264 解码 + fps/split/palettegen/paletteuse 滤镜 + gif 编码
#        - MD5 重封装：容器 copy 写 metadata
#        - 裁剪备用路线：mp4 流复制
#   2) 支持 armeabi-v7a：用法 `build-ffmpeg.sh [arm64-v8a|armeabi-v7a]`（默认 arm64-v8a）。
#
# 注意：本构建仍为 --disable-gpl，**没有 H.264 编码器**（无 libx264）。实况视频裁剪的
# 精确重编码走 Android MediaCodec（见 VideoTrimmer.kt），ffmpeg 只负责流复制兜底。
#
# 许可证：--disable-gpl --disable-nonfree，产物为 LGPL，可随闭源 App 分发。
# 用法（必须在 Git Bash 里跑，ffmpeg 的 configure 是 POSIX sh 脚本）：
#   "D:/Dev-env/Git/usr/bin/bash.exe" android/tools/build-ffmpeg.sh arm64-v8a
#   "D:/Dev-env/Git/usr/bin/bash.exe" android/tools/build-ffmpeg.sh armeabi-v7a
set -euo pipefail

export PATH="/usr/bin:/bin:$PATH"

NDK="/d/Dev-env/AndroidSDK/ndk-r30"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/windows-x86_64"
API=26

ABI="${1:-arm64-v8a}"
case "$ABI" in
  arm64-v8a)
    ARCH="aarch64"
    CPU="armv8-a"
    CC="$TOOLCHAIN/bin/aarch64-linux-android${API}-clang"
    CXX="$TOOLCHAIN/bin/aarch64-linux-android${API}-clang++"
    EXTRA_CFLAGS="-fPIE"
    EXTRA_ARM=""
    ;;
  armeabi-v7a)
    ARCH="arm"
    CPU="armv7-a"
    CC="$TOOLCHAIN/bin/armv7a-linux-androideabi${API}-clang"
    CXX="$TOOLCHAIN/bin/armv7a-linux-androideabi${API}-clang++"
    EXTRA_CFLAGS="-fPIE -march=armv7-a -mfpu=neon -mfloat-abi=softfp"
    EXTRA_ARM="--enable-neon"
    ;;
  *)
    echo "不支持的 ABI：$ABI（只支持 arm64-v8a / armeabi-v7a）" >&2
    exit 1
    ;;
esac

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ANDROID_DIR="$(cd "$HERE/.." && pwd)"
SRC="$ANDROID_DIR/.build-tmp/ffmpeg-9.0.2"
OUT="$ANDROID_DIR/app/src/main/jniLibs/$ABI"
BUILD_COPY="$ANDROID_DIR/.build-tmp/ffmpeg-9.0.2-$ABI"

# NDK 的 make 不在 PATH 上，且必须是它 —— 系统里没有别的 make
export PATH="$TOOLCHAIN/bin:$NDK/prebuilt/windows-x86_64/bin:$PATH"
# 路径一律用 POSIX 形式（/d/...）。本脚本里所有路径都由 pwd / BASH_SOURCE 推导，
# 天然是 POSIX 形式；MSYS 会在把这些参数交给原生程序（clang、make）时自动转换。
# 千万不要设 MSYS_NO_PATHCONV=1 来「避免改写」—— 那会让原生 clang 收到
# 未转换的 /d/... 路径，连测试程序都链接不出来（表现为 "C compiler test failed"）。

for f in "$SRC/configure" "$CC"; do
  [ -e "$f" ] || { echo "缺少必需文件：$f" >&2; exit 1; }
done

# 每种 ABI 用独立的源码副本：ffmpeg 必须源码树内构建（见原说明），
# 共用一份会被另一种 ABI 的 config.mak 污染。
if [ "$ABI" != "arm64-v8a" ] && [ ! -d "$BUILD_COPY" ]; then
  echo "==> 复制源码树给 $ABI"
  cp -a "$SRC" "$BUILD_COPY"
fi
if [ "$ABI" != "arm64-v8a" ]; then
  SRC="$BUILD_COPY"
fi

cd "$SRC"
if [ -f ffbuild/config.mak ]; then
  echo "==> 清理上一次的构建产物"
  make distclean >/dev/null 2>&1 || rm -rf ffbuild/config.mak ffbuild/config.sh config.h config_components.h
fi

echo "==> configure ($ABI)"
"./configure" \
  --prefix="$ANDROID_DIR/.build-tmp/ffmpeg-out-$ABI" \
  --target-os=android \
  --arch="$ARCH" \
  --cpu="$CPU" \
  --enable-cross-compile \
  --cc="$CC" \
  --cxx="$CXX" \
  --ar="$TOOLCHAIN/bin/llvm-ar" \
  --ranlib="$TOOLCHAIN/bin/llvm-ranlib" \
  --nm="$TOOLCHAIN/bin/llvm-nm" \
  --strip="$TOOLCHAIN/bin/llvm-strip" \
  --sysroot="$TOOLCHAIN/sysroot" \
  --enable-static --disable-shared \
  --disable-programs --enable-ffmpeg \
  --disable-doc --disable-htmlpages --disable-manpages --disable-podpages --disable-txtpages \
  --disable-avdevice \
  --disable-gpl --disable-nonfree \
  --disable-autodetect \
  --disable-vulkan --disable-v4l2-m2m \
  --disable-debug \
  --enable-small \
  --enable-runtime-cpudetect \
  $EXTRA_ARM \
  --disable-everything \
  --enable-ffmpeg \
  --enable-protocol=file,pipe \
  --enable-demuxer=mov,matroska,flv,mpegts,aac,mp3,ogg,wav,image2,mjpeg,gif,hls,image2pipe \
  --enable-muxer=mp4,mov,ipod,matroska,gif,image2,image2pipe,adts,mjpeg,null \
  --enable-decoder=h264,hevc,vp8,vp9,av1,mpeg4,mpeg2video,mjpeg,png,webp,gif,aac,mp3,mp2,opus,vorbis,flac,pcm_s16le,pcm_s16be,pcm_s24le,pcm_f32le \
  --enable-encoder=aac,mjpeg,png,gif \
  --enable-parser=h264,hevc,vp8,vp9,av1,mpeg4video,mpegvideo,mjpeg,png,aac,aac_latm,mp3,opus,vorbis,flac \
  --enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc,extract_extradata,vp9_superframe,mjpeg2jpeg \
  --enable-filter=scale,format,fps,split,palettegen,paletteuse,aresample,aformat,anull,trim,atrim,setpts,asetpts,crop,pad,transpose,vflip,hflip \
  --extra-cflags="$EXTRA_CFLAGS" \
  --extra-ldflags="-pie -Wl,-z,max-page-size=16384 -static-libstdc++"

echo "==> make"
# 并行度不用拉满：Windows 上 make 调 sh 有命令行长度上限，
# 线程给太多反而更容易撞上 "command line too long"
JOBS="$(nproc 2>/dev/null || echo 4)"
[ "$JOBS" -gt 8 ] && JOBS=8
make -j"$JOBS"

echo "==> strip"
"$TOOLCHAIN/bin/llvm-strip" --strip-all ffmpeg

echo "==> install"
mkdir -p "$OUT"
# 装成 .so 后缀是安卓的规矩：只有 nativeLibraryDir 下的文件才允许被执行，
# 而 AGP 只把 jniLibs/*.so 解包到那里（见 app/build.gradle.kts 的 useLegacyPackaging）。
cp ffmpeg "$OUT/libffmpeg.so"

echo "==> done ($ABI)"
ls -l "$OUT/libffmpeg.so"
"$TOOLCHAIN/bin/llvm-readelf" -h "$OUT/libffmpeg.so" | grep -E "Class|Machine|Type"
"$TOOLCHAIN/bin/llvm-readelf" -l "$OUT/libffmpeg.so" | grep -E "LOAD" || true
