#!/bin/sh
# Builds virglrenderer's vtest server for Android (arm64) and installs it as
# libvirgl.so into jniLibs, the only place Android lets an app execute from.
# The server renders OpenGL for machines on the phone's GPU: started with
# --use-egl-surfaceless --use-gles --multi-clients --socket-path
# <rootfs>/tmp/.virgl_test, programs in the machine use it with
# GALLIUM_DRIVER=virpipe.
#
# GpuBridge.kt starts it with every machine. Programs that turn other windows
# into textures (compositors such as Cinnamon) also need libvirtola-gl.so in
# the machine (native/gl), which works around a Mesa crash with virpipe.
# Tested on a Galaxy S21 (Mali-G78): Cinnamon moves windows at ~40% CPU
# instead of 150-300% with Mesa's llvmpipe; glxgears ~320 instead of ~200 fps.
# Also runs Cinnamon on a Galaxy S23 (Adreno 740).
#
# Needs the Android NDK, curl, ninja and python3; meson is fetched if missing.
set -eu
cd "$(dirname "$0")"

NDK=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* | sort -V | tail -1)}
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
WORK=$PWD/.build
OUT=../../android/app/src/main/jniLibs/arm64-v8a/libvirgl.so

VIRGL=1.3.0
VIRGL_SHA=56170f8caa1bb642a2624b649e3bcca095ec2834814e5c308efc8a85a709e4ce
EPOXY=1.5.10
EPOXY_SHA=a7ced37f4102b745ac86d6a70a9da399cc139ff168ba6b8002b4d8d43c900c15
MESON=1.6.1
# Of meson-$MESON.tar.gz; its release signature (Jussi Pakkanen,
# 19E2D6D9B46D8DAA6288F877C24E631BABB1FE70) checked when pinned.
MESON_SHA=1eca49eb6c26d58bbee67fd3337d8ef557c0804e30a6d16bfdf269db997464de

fetch() { # <url> <sha256> <file>; also checks a file fetched before
    if [ ! -e "$3" ]; then
        curl -sSfL -o "$3.part" "$1"
        mv "$3.part" "$3"
    fi
    echo "$2  $3" | sha256sum -c --quiet || { rm -f "$3"; exit 1; }
}

mkdir -p "$WORK"
cd "$WORK"
fetch "https://gitlab.freedesktop.org/virgl/virglrenderer/-/archive/virglrenderer-$VIRGL/virglrenderer-virglrenderer-$VIRGL.tar.gz" \
    "$VIRGL_SHA" virgl.tar.gz
fetch "https://github.com/anholt/libepoxy/archive/refs/tags/$EPOXY.tar.gz" "$EPOXY_SHA" epoxy.tar.gz

MESON_CMD=meson
if ! command -v meson >/dev/null; then
    if [ ! -d "meson-$MESON" ]; then
        fetch "https://github.com/mesonbuild/meson/releases/download/$MESON/meson-$MESON.tar.gz" \
            "$MESON_SHA" "meson-$MESON.tar.gz"
        tar xzf "meson-$MESON.tar.gz"
    fi
    MESON_CMD="python3 $WORK/meson-$MESON/meson.py"
fi

SRC=virglrenderer-virglrenderer-$VIRGL
rm -rf "$SRC"
tar xzf virgl.tar.gz
tar xzf epoxy.tar.gz
mv "libepoxy-$EPOXY" "$SRC/subprojects/libepoxy"
patch -d "$SRC" -p1 -s < ../android.patch

cat > android.ini <<INI
[binaries]
c = ['$BIN/aarch64-linux-android30-clang', '-DVIRTOLA_NO_ANDROID_OS']
ar = '$BIN/llvm-ar'
strip = '$BIN/llvm-strip'
pkg-config = 'false'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
INI

$MESON_CMD setup "$SRC/build" "$SRC" --cross-file android.ini \
    -Dbuildtype=release -Ddefault_library=static -Dplatforms=egl -Dvenus=false \
    -Ddrm-renderers=[] -Dtests=false \
    -Dlibepoxy:glx=no -Dlibepoxy:x11=false -Dlibepoxy:egl=yes -Dlibepoxy:tests=false
ninja -C "$SRC/build" vtest/virgl_test_server
"$BIN/llvm-strip" -o "$OLDPWD/$OUT" "$SRC/build/vtest/virgl_test_server"
echo "Built $OUT"
