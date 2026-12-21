#!/bin/sh
# Builds the X server (xorg-server's Xvfb) for Android, so the display of a
# machine runs as a native process outside proot: in proot, each of the X
# server's socket calls stops it for the tracer (about 100 us each), and the
# X server handles thousands per second.
#
# Libraries it needs are built static from X.Org's sources: xorgproto,
# xtrans, libXau, libfontenc, libXfont2 (without FreeType: the server only
# needs its built-in fonts; clients render their own text), pixman, and
# sha1/ (SHA-1 for xorg-server's "libsha1" choice). Of libxkbfile only the
# headers: the server uses none of its functions. For DRI3 (GPU clients
# hand over their buffers instead of copying them through the socket):
# libxshmfence, and libdrm's headers only; Vulkan's headers for copying
# frames on the GPU with ../turnip's Android build (hw/vfb/vfbgpu.c,
# loaded at run time). android.patch,
# xtrans-android.patch and xshmfence-android.patch adapt them to Android
# (no /tmp, no /bin/sh, no xkbcomp next to the server, no values.h); see
# there.
#
# Installs into the app's native libraries (Android only runs app files from
# there, named lib*.so):
#   libxvfb.so   Xvfb
#
# Needs the Android NDK (clang, lld), curl, make, ninja, pkg-config, python3;
# meson is fetched if missing.
set -eu
cd "$(dirname "$0")"

NDK=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* | sort -V | tail -1)}
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
# API 26: SysV shared memory functions (failing on Android, but declared)
# and later AHardwareBuffer. Below that the app keeps Xvfb in the machine.
API=26
TARGET=aarch64-linux-android$API
WORK=$PWD/.build
PREFIX=$WORK/prefix
LIBS=../../android/app/src/main/jniLibs/arm64-v8a

MESON=1.6.1
MESON_SHA=1eca49eb6c26d58bbee67fd3337d8ef557c0804e30a6d16bfdf269db997464de
XSERVER=21.1.26
XSERVER_SHA=c8609f9cdafde14de7ec7cb406dac9507add1d536df8d3c3e3d3d9c1cd864066
XORGPROTO=2026.1
XORGPROTO_SHA=f9bfe4a9ed8c8ab9d2a3b0d49797f046052dadd06b7a8b45dbffaffb137e8290
XTRANS=1.6.0
XTRANS_SHA=faafea166bf2451a173d9d593352940ec6404145c5d1da5c213423ce4d359e92
XAU=1.0.12
XAU_SHA=74d0e4dfa3d39ad8939e99bda37f5967aba528211076828464d2777d477fc0fb
FONTENC=1.1.10
FONTENC_SHA=daa186a49e3cc2b6fc585ca09971351e6f010f618abc6a164eda82e42e4aa4d6
XFONT2=2.0.10
XFONT2_SHA=cef1f4ad9cd69f439bb1ac484bdc8f9d7f8e70215b92d8ca86b96e31513e5f9c
XKBFILE=1.2.0
XKBFILE_SHA=7f71884e5faf56fb0e823f3848599cf9b5a9afce51c90982baeb64f635233ebf
XSHMFENCE=1.3.3
XSHMFENCE_SHA=d4a4df096aba96fea02c029ee3a44e11a47eb7f7213c1a729be83e85ec3fde10
LIBDRM=2.4.125
LIBDRM_SHA=d4bae92797a50f81a93524762e0410a49cd84cfa0f997795bc0172ac8fb1d96a
PIXMAN=0.46.4
PIXMAN_SHA=d09c44ebc3bd5bee7021c79f922fe8fb2fb57f7320f55e97ff9914d2346a591c
# Only for its GL and Vulkan headers; the same release as ../turnip.
MESA=25.2.8
MESA_SHA=097842f3e49d996868b38688db87b006f7d4541e93ce86d2f341d8b3e7be7c93

X=https://www.x.org/releases/individual

fetch() { # <url> <file> <sha256>
    [ -e "$WORK/$2" ] || curl -fL --retry 3 -o "$WORK/$2.part" "$1"
    [ -e "$WORK/$2" ] || mv "$WORK/$2.part" "$WORK/$2"
    echo "$3  $WORK/$2" | sha256sum -c --quiet
}

unpack() { # <file> -> source directory, fresh
    dir=$WORK/$(basename "$1" | sed -E 's/\.tar\.(xz|gz)$//')
    rm -rf "$dir"
    tar -xf "$WORK/$1" -C "$WORK"
    echo "$dir"
}

mkdir -p "$WORK"
fetch "https://github.com/mesonbuild/meson/releases/download/$MESON/meson-$MESON.tar.gz" meson.tar.gz "$MESON_SHA"
fetch "$X/xserver/xorg-server-$XSERVER.tar.xz" "xorg-server-$XSERVER.tar.xz" "$XSERVER_SHA"
fetch "$X/proto/xorgproto-$XORGPROTO.tar.xz" "xorgproto-$XORGPROTO.tar.xz" "$XORGPROTO_SHA"
fetch "$X/lib/xtrans-$XTRANS.tar.xz" "xtrans-$XTRANS.tar.xz" "$XTRANS_SHA"
fetch "$X/lib/libXau-$XAU.tar.xz" "libXau-$XAU.tar.xz" "$XAU_SHA"
fetch "$X/lib/libfontenc-$FONTENC.tar.xz" "libfontenc-$FONTENC.tar.xz" "$FONTENC_SHA"
fetch "$X/lib/libXfont2-$XFONT2.tar.xz" "libXfont2-$XFONT2.tar.xz" "$XFONT2_SHA"
fetch "$X/lib/libxkbfile-$XKBFILE.tar.xz" "libxkbfile-$XKBFILE.tar.xz" "$XKBFILE_SHA"
fetch "$X/lib/libxshmfence-$XSHMFENCE.tar.xz" "libxshmfence-$XSHMFENCE.tar.xz" "$XSHMFENCE_SHA"
fetch "https://dri.freedesktop.org/libdrm/libdrm-$LIBDRM.tar.xz" "libdrm-$LIBDRM.tar.xz" "$LIBDRM_SHA"
fetch "https://cairographics.org/releases/pixman-$PIXMAN.tar.gz" "pixman-$PIXMAN.tar.gz" "$PIXMAN_SHA"
fetch "https://archive.mesa3d.org/mesa-$MESA.tar.xz" "mesa-$MESA.tar.xz" "$MESA_SHA"

if command -v meson >/dev/null; then
    MESON_CMD=meson
else
    [ -d "$WORK/meson-$MESON" ] || tar -xzf "$WORK/meson.tar.gz" -C "$WORK"
    MESON_CMD="python3 $WORK/meson-$MESON/meson.py"
fi

rm -rf "$PREFIX"
mkdir -p "$PREFIX/lib/pkgconfig"
export PKG_CONFIG_LIBDIR="$PREFIX/lib/pkgconfig:$PREFIX/share/pkgconfig"
export PKG_CONFIG_SYSROOT_DIR=

CROSS=$WORK/android.ini
cat > "$CROSS" <<EOF
[binaries]
c = ['$BIN/clang', '--target=$TARGET']
cpp = ['$BIN/clang++', '--target=$TARGET']
ar = '$BIN/llvm-ar'
strip = '$BIN/llvm-strip'
pkg-config = 'pkg-config'

[built-in options]
c_args = ['-I$PREFIX/include']
c_link_args = ['-L$PREFIX/lib']
default_library = 'static'
prefer_static = true
prefix = '$PREFIX'
libdir = 'lib'

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
EOF

meson_build() { # <source dir> [options...]
    src=$1
    shift
    $MESON_CMD setup --reconfigure --cross-file "$CROSS" "$src/build" "$src" "$@"
    ninja -C "$src/build" install
}

autotools_build() { # <source dir> [configure options...]
    src=$1
    shift
    (cd "$src" && CC="$BIN/clang --target=$TARGET" AR="$BIN/llvm-ar" RANLIB="$BIN/llvm-ranlib" \
        CFLAGS="-O2 -fPIC" CPPFLAGS="-I$PREFIX/include" LDFLAGS="-L$PREFIX/lib" \
        ./configure --host=aarch64-linux-android --prefix="$PREFIX" \
            --enable-static --disable-shared "$@" &&
        make -j"$(nproc)" install)
}

meson_build "$(unpack "xorgproto-$XORGPROTO.tar.xz")"
XTRANS_SRC=$(unpack "xtrans-$XTRANS.tar.xz")
patch -d "$XTRANS_SRC" -p1 < xtrans-android.patch
autotools_build "$XTRANS_SRC"
meson_build "$(unpack "libXau-$XAU.tar.xz")"
meson_build "$(unpack "libfontenc-$FONTENC.tar.xz")"
autotools_build "$(unpack "libXfont2-$XFONT2.tar.xz")" --disable-freetype --disable-devel-docs
meson_build "$(unpack "pixman-$PIXMAN.tar.gz")" -Dtests=disabled -Ddemos=disabled -Dgtk=disabled -Dlibpng=disabled

XKBFILE_SRC=$(unpack "libxkbfile-$XKBFILE.tar.xz")
mkdir -p "$PREFIX/include/X11/extensions"
cp "$XKBFILE_SRC"/include/X11/extensions/*.h "$PREFIX/include/X11/extensions/"
cat > "$PREFIX/lib/pkgconfig/xkbfile.pc" <<EOF
Name: xkbfile
Description: libxkbfile's headers only
Version: $XKBFILE
Cflags: -I$PREFIX/include
EOF

# Fences in shared memory, which DRI3 clients and the server both signal.
XSHMFENCE_SRC=$(unpack "libxshmfence-$XSHMFENCE.tar.xz")
patch -d "$XSHMFENCE_SRC" -p1 < xshmfence-android.patch
autotools_build "$XSHMFENCE_SRC"

# DRI3 needs libdrm's headers only (formats and modifiers of buffers): there
# is no DRM device to talk to (android.patch: hw/vfb/vfbdri3.c).
LIBDRM_SRC=$(unpack "libdrm-$LIBDRM.tar.xz")
mkdir -p "$PREFIX/include/libdrm"
cp "$LIBDRM_SRC"/include/drm/*.h "$PREFIX/include/libdrm/"
cat > "$PREFIX/lib/pkgconfig/libdrm.pc" <<EOF
Name: libdrm
Description: libdrm's headers only
Version: $LIBDRM
Cflags: -I$PREFIX/include/libdrm
EOF

# GLX needs GL's headers only: clients render with their own driver, so the
# server has none (android.patch: glx/glxdirect.c).
rm -rf "$WORK/mesa-$MESA"
tar -xf "$WORK/mesa-$MESA.tar.xz" -C "$WORK" "mesa-$MESA/include/GL" "mesa-$MESA/include/KHR" \
    "mesa-$MESA/include/vulkan" "mesa-$MESA/include/vk_video"
cp -r "$WORK/mesa-$MESA/include/GL" "$WORK/mesa-$MESA/include/KHR" \
    "$WORK/mesa-$MESA/include/vulkan" "$WORK/mesa-$MESA/include/vk_video" "$PREFIX/include/"
cat > "$PREFIX/lib/pkgconfig/gl.pc" <<EOF
Name: gl
Description: GL's headers only
Version: $MESA
Cflags: -I$PREFIX/include
EOF

# sha1/: a static library with a pkg-config file, as xorg-server looks for it.
"$BIN/clang" --target=$TARGET -O2 -fPIC -c sha1/sha1.c -o "$WORK/sha1.o"
"$BIN/llvm-ar" rcs "$PREFIX/lib/libsha1.a" "$WORK/sha1.o"
cp sha1/libsha1.h "$PREFIX/include/"
cat > "$PREFIX/lib/pkgconfig/libsha1.pc" <<EOF
Name: libsha1
Description: SHA-1 for the X server
Version: 1.0
Libs: -L$PREFIX/lib -lsha1
Cflags: -I$PREFIX/include
EOF

SRC=$(unpack "xorg-server-$XSERVER.tar.xz")
patch -d "$SRC" -p1 < android.patch
meson_build "$SRC" \
    -Dxvfb=true -Dxorg=false -Dxephyr=false -Dxnest=false -Dxwin=false \
    -Dglamor=false -Dglx=true -Ddri1=false -Ddri2=false -Ddri3=true -Ddrm=false \
    -Dudev=false -Dudev_kms=false -Dhal=false -Dsystemd_logind=false \
    -Dxdmcp=false -Dxdm-auth-1=false -Dsecure-rpc=false -Dxselinux=false \
    -Dlisten_tcp=false -Dlisten_local=false -Dlisten_unix=true \
    -Ddefault_font_path=built-ins \
    -Dsha1=libsha1 -Dlibunwind=false -Ddocs=false -Ddevel-docs=false

mkdir -p "$LIBS"
"$BIN/llvm-strip" -o "$LIBS/libxvfb.so" "$SRC/build/hw/vfb/Xvfb"
chmod 755 "$LIBS/libxvfb.so"
echo "Built $LIBS/libxvfb.so"
