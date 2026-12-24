#!/bin/sh
# Builds Mesa's OpenGL side for machines (Debian arm64): Zink with GLX, EGL
# and GBM, the same Mesa version Debian ships to machines (trixie-backports),
# so that Virtola can fix what Debian's build gets wrong on phones without
# waiting for Debian or Mesa: zink-readback-deadlock.patch,
# kopper-pixmap-without-dri3.patch and kopper-notify-msc-serial.patch, see
# below.
#
# Machines on Turnip (VIRTOLA_GPU=turnip, see GpuBridge.kt) load it through
# LD_LIBRARY_PATH; Debian's Mesa stays installed and is used everywhere else
# (virgl, software rendering). Only Zink is built: no LLVM, no other drivers.
#
# Installs into the guest files the app copies into every machine, under
# usr/local/lib/virtola/mesa/:
#   libGLX_mesa.so.0, libEGL_mesa.so.0   GLVND's vendor libraries
#   libgbm.so.1, gbm/dri_gbm.so          GBM and its backend
#   dri/zink_dri.so                      the loader's driver entry
#   libgallium-$MESA.so                  where all of it lives
# Files are stored under the names programs load them by: assets cannot
# hold symbolic links.
#
# Needs the Android NDK (clang, lld), curl, ninja, pkg-config, python3 with
# mako, yaml and packaging, bison and flex; meson is fetched if missing or
# too old.
set -eu
cd "$(dirname "$0")"

NDK=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* | sort -V | tail -1)}
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
WORK=$PWD/.build
SYSROOT=$WORK/sysroot
GUEST_DIR=usr/local/lib/virtola/mesa
OUT=../../android/app/src/main/assets/guest/$GUEST_DIR

# Debian's version (mesa 26.1.6-1~bpo13+1); its own patches only touch tests
# and the Hurd port.
MESA=26.1.6
MESA_SHA=5296b88a0f1e012e2cb9ada150a2bbadf728ca81e5a4fb2ab43c83a4d2158606
MESON=1.7.2
# Of meson-$MESON.tar.gz; its release signature (Eli Schwartz, subkey
# 60411304C09D36628340EEFFCEB167EFB5722BD6) checked when pinned.
MESON_SHA=4d40d63aa748a9c139cc41ab9bffe43edd113c5639d78bde81544ca955aea890

# Headers and libraries to build against, from the Debian release machines
# run (trixie, arm64): <pool path> <sha256>, the sums as in Debian's
# package indices.
POOL=https://deb.debian.org/debian/pool/main
PACKAGES="
g/glibc/libc6_2.41-12+deb13u6_arm64.deb ebcfd639bfc151e63d4826ea573aebc2a1cda2e0558b544fe712ea0fbd58ac30
g/glibc/libc6-dev_2.41-12+deb13u6_arm64.deb 8d673c98e7eace49037a0133dbb17dd0387ce7d23bee6d9b717df0c4f0e04a77
l/linux/linux-libc-dev_6.12.95-1~bpo12+1_all.deb 92b5dbdfb468b91d129e56cc0f361f3efbf16bf7aabf8db997b69e0d80482280
g/gcc-14/libstdc++-14-dev_14.2.0-19_arm64.deb 8760122d044cd8eb8c69426311d6b5ce7bb8f0f76e9cda1944d153ae878138f8
g/gcc-14/libgcc-14-dev_14.2.0-19_arm64.deb 64b8ebc7182a69aa9525df6eab5e7eb849b947e350d821549f8a8a3e9b19e5ba
g/gcc-14/libstdc++6_14.2.0-19_arm64.deb 6669b0c52a2e7c6af9adfdabce3ff6e286065cdfbc7b85280862b5f799daebee
g/gcc-14/libgcc-s1_14.2.0-19_arm64.deb 1108bc87879833d6d9a145f22a4a15cddb34e065b4b5f4b97bee586adbac2851
libx/libx11/libx11-dev_1.8.12-1_arm64.deb 147ce590c806ed92d26fa8eaf74f2021043afcb2a828bfc72c4bca2d15df4131
libx/libx11/libx11-6_1.8.12-1_arm64.deb 646f2d3f2165c8eebceb7f4aaca31e97a818bb11a045964833a9f764b738bac2
libx/libx11/libx11-xcb-dev_1.8.12-1_arm64.deb ae9d34e7847144e395047478a7397ab7725172c8fd271a125cb08d59b61ee7c6
libx/libx11/libx11-xcb1_1.8.12-1_arm64.deb 1eafaa4295e129d6a81e742ab8da43194daa6b916199923c8cef8ad358985894
libx/libxcb/libxcb1-dev_1.17.0-2+b1_arm64.deb 0a9a765046310884153ccf124c9dde25766274d6ce3edb1cb908a156d9613488
libx/libxcb/libxcb1_1.17.0-2+b1_arm64.deb d0178198e80ed4cacdececabe2c112ec88c7a9258cc11a55b8e267ab14a90d82
libx/libxcb/libxcb-dri3-dev_1.17.0-2+b1_arm64.deb 82757f3c302554195e68ba6d0ec637b6990d2e7e9fa814958d8f7587692e09d8
libx/libxcb/libxcb-dri3-0_1.17.0-2+b1_arm64.deb 247bf758dd78d6c285fdd47942ddacf4a3189fd50de4f0891c9bd9aea12da3a1
libx/libxcb/libxcb-dri2-0-dev_1.17.0-2+b1_arm64.deb c9981764bf535c553512c78832cbae8bfb4253450d7d4d440474c1123280197b
libx/libxcb/libxcb-dri2-0_1.17.0-2+b1_arm64.deb 2ece173d23261206fe382fd4ecb03512b8ee1530f547d5d370188727d9fb3b7b
libx/libxcb/libxcb-glx0-dev_1.17.0-2+b1_arm64.deb 5bb1a7338ccd919ff748af054605691a1016b0e531f573ea09c230d9c399c8be
libx/libxcb/libxcb-glx0_1.17.0-2+b1_arm64.deb a0d96ab5faea8fa1f3e095d6236597622a6b763f061f8f9fa23b77733608fdbc
libx/libxcb/libxcb-present-dev_1.17.0-2+b1_arm64.deb fcff4f06b53014f5634f6494684d010b59734a43104f04ffeff31764638367d3
libx/libxcb/libxcb-present0_1.17.0-2+b1_arm64.deb 73521d715554a2230901d1d480465d6358b3083a5ce8801639595ffde6f31441
libx/libxcb/libxcb-xfixes0-dev_1.17.0-2+b1_arm64.deb f243e452de25088b159b96970a8501d0cffd016dacaf59bce49957575317196c
libx/libxcb/libxcb-xfixes0_1.17.0-2+b1_arm64.deb 19cdb8502827bc010993e69eaba09c670024976f7edd35b2b504bd646b141b0a
libx/libxcb/libxcb-sync-dev_1.17.0-2+b1_arm64.deb 1bb0a6f71f329ed31ecaf76d4eacd603185a151b5e92597faaabbb3104572168
libx/libxcb/libxcb-sync1_1.17.0-2+b1_arm64.deb eb428ac77daac9e5eea8a4e9ba48d1d78cc8ca400e415c8e4628cc729c6f4749
libx/libxcb/libxcb-shm0-dev_1.17.0-2+b1_arm64.deb dd6a8c531714063b0f9ec5c231d3dd9d4f7444f9e4ad6124abc56291ee4493d8
libx/libxcb/libxcb-shm0_1.17.0-2+b1_arm64.deb e9e871dc5d2f9265eb5d3028f0d0545cb6f8b748a68997b4c43f5a9416c7ead7
libx/libxcb/libxcb-randr0-dev_1.17.0-2+b1_arm64.deb 7917e26c770740c1d867aff58c8871664e6967e5f6a3b8bd6dafbc4470ed12a8
libx/libxcb/libxcb-randr0_1.17.0-2+b1_arm64.deb dbeb78d1d032959fe65548758ab12bfc6bb5919ec2984c3d871496b52aef929a
libx/libxcb/libxcb-render0-dev_1.17.0-2+b1_arm64.deb 6b6851e5ab3faea76e00aadba44735b3130c2aeed832048561f504e3f0742255
libx/libxcb/libxcb-render0_1.17.0-2+b1_arm64.deb 7d6faf0afad0b27a047bbf320bf80999e94b7e6a0f73e42069e8b08958910466
libx/libxcb/libxcb-shape0-dev_1.17.0-2+b1_arm64.deb 4674f29c965bda147c3ced4f58a82245f19294c036402c2313b764bdd99c8179
libx/libxcb/libxcb-shape0_1.17.0-2+b1_arm64.deb 49f24031f68b9188524954fd1cc237d7cbfe9392d91624cef88d06be13c8075f
libx/libxshmfence/libxshmfence-dev_1.3.3-1_arm64.deb a341b9c9b2f2ec0d6fcca9ed634b47e5bc2e8ff46a48b7576a3add4d8aa1e0df
libx/libxshmfence/libxshmfence1_1.3.3-1_arm64.deb 34b494c83cebcf138d1f87c2cbdd5ee8efe9da2befbd69c2a025b0e214c64d2d
libx/libxext/libxext-dev_1.3.4-1+b3_arm64.deb 8e4334abc63d18cb9074aa4571c8fa4aa43fced729fa9c2137179864bb4dd0f9
libx/libxext/libxext6_1.3.4-1+b3_arm64.deb 27cf208c6d2924b22ed3b9ceff304b992e1f07ef7b0ef00239585595581dac99
libx/libxfixes/libxfixes-dev_6.0.0-2+b4_arm64.deb e74bfebdf2fda7e2d4ce82ea5e9f9affa0b32e3dff92432ab246d8424fe93371
libx/libxfixes/libxfixes3_6.0.0-2+b4_arm64.deb d29134cbb9230a50ba1d097743d4d4fcf7826c6b48a2d8a303a0e3fc20b837e6
libx/libxxf86vm/libxxf86vm-dev_1.1.4-1+b4_arm64.deb 55b4f4c11c2fe9d6bb87eda4e59e6fa58b79841431543ae2d4ee86dea8bc8d54
libx/libxxf86vm/libxxf86vm1_1.1.4-1+b4_arm64.deb 9ed4bb25e311486207eeaa609decc3905aa9071c4c7f2a605829e3a79ec88b83
libx/libxrandr/libxrandr-dev_1.5.4-1+b3_arm64.deb d664c2210c38fd821cd4115e66411db6e02e0e42e684c04b274025f3a7150c54
libx/libxrandr/libxrandr2_1.5.4-1+b3_arm64.deb 607a23d6d2cb920e000b24870531a86821cf4e141a4eb0bf38212b47b892d597
libx/libxrender/libxrender-dev_0.9.12-1_arm64.deb dc1434f847bb727248d6ef219acd814c0b3fe0f846bf7db08320c18e34d09adb
libx/libxrender/libxrender1_0.9.12-1_arm64.deb 28396c96e460288d5851913121b053609f7ff34f996d78d7a38c1d2b6ab9f006
libd/libdrm/libdrm-dev_2.4.124-2_arm64.deb 7871c74757d8d000c900dbbdb0e81a2665893fcab1704b6019953529bb4c0f4a
libd/libdrm/libdrm2_2.4.124-2_arm64.deb b535506630bb6a9a616bc07caf3b29915f980d8c3437852fb96ea64fb1a8a3f8
libg/libglvnd/libglvnd-core-dev_1.7.0-1+b2_arm64.deb 68452567d4c72c538b53b0092a1bd955dd4c5e6949b883e3024b3e65dbe88553
e/expat/libexpat1-dev_2.9.0-1~deb13u1_arm64.deb d8bc76e2628931aff14bebc69fcfdc1597e0f467db56a3cabb98ce544c6dea75
e/expat/libexpat1_2.9.0-1~deb13u1_arm64.deb d9e1c50fcdad079fe16d77f1578adcc763be1bf7f2da7fa8adca7010b0c84c83
libz/libzstd/libzstd-dev_1.5.7+dfsg-1_arm64.deb 05cf42de5c9fdf17f49f663b47bfe736f10fbc7080fcc3a86ac43d5d670de149
libz/libzstd/libzstd1_1.5.7+dfsg-1_arm64.deb 924540bd59fdbfa77a0604360efdaca54411a43daf11c7e002a3c64791b67448
x/xorgproto/x11proto-dev_2024.1-1_all.deb 6a6764500eb8171d3cd6d793c09902974f8ea87bd20c68d9eac5f1eeaf3fc407
libx/libxau/libxau-dev_1.0.11-1_arm64.deb 23888468fec6be4391ea25e2029dfa977582e3923c3d7c9e4296ca622a78995e
libx/libxau/libxau6_1.0.11-1_arm64.deb ac1061728670f4626adaa1288953a0e6fb801c9cae72ee1c3231e63e2609d23a
libx/libxdmcp/libxdmcp-dev_1.1.5-1_arm64.deb 77962fd08ba0f4aca39060b9e19a4cfb726f678a45c9ba6cf33079a006bcad1e
libx/libxdmcp/libxdmcp6_1.1.5-1_arm64.deb e10bbb0802181992ecf091e9425171850eee16068729c109214ba4924f81fb52
libb/libbsd/libbsd0_0.12.2-2_arm64.deb 6827c1b3ad8dcbf3478803f9150359433e3376a3bde01c4503888a22eb3924e3
libm/libmd/libmd0_1.1.0-2+b1_arm64.deb 772e86842fd3fa1816a0cfee4833a73996aaa550461491543b886b9c8f999052
z/zlib/zlib1g-dev_1.3.dfsg+really1.3.1-1+deb13u1_arm64.deb b8f6740af90accda9a571ae7f3e5b0a40a83c2e9d095f4cab56b92b8ae744757
z/zlib/zlib1g_1.3.dfsg+really1.3.1-1+deb13u1_arm64.deb 0e41b3d7ad8ad7fcd36dd4d61ca91a70018478fc4af652e044f4be770784ddff
"

fetch() { # <url> <sha256> <file>; also checks a file fetched before
    if [ ! -e "$3" ]; then
        curl -sSfL -o "$3.part" "$1"
        mv "$3.part" "$3"
    fi
    echo "$2  $3" | sha256sum -c --quiet || { rm -f "$3"; exit 1; }
}

mkdir -p "$WORK/debs"
cd "$WORK"
if [ ! -e "$SYSROOT/.done" ]; then
    rm -rf "$SYSROOT"
    echo "$PACKAGES" | while read -r p sha; do
        [ -n "$p" ] || continue
        fetch "$POOL/$p" "$sha" "debs/${p##*/}"
        dpkg-deb -x "debs/${p##*/}" "$SYSROOT"
    done
    # Debian's links to libraries are absolute; point them into the sysroot.
    find "$SYSROOT" -type l | while read -r link; do
        case "$(readlink "$link")" in
            /*) ln -sfn "$SYSROOT$(readlink "$link")" "$link" ;;
        esac
    done
    # Debian merged /lib into /usr/lib; linker scripts still name /lib.
    ln -sfn usr/lib "$SYSROOT/lib"
    touch "$SYSROOT/.done"
fi

fetch "https://archive.mesa3d.org/mesa-$MESA.tar.xz" "$MESA_SHA" mesa.tar.xz

MESON_CMD=meson
if ! command -v meson >/dev/null || [ "$(printf '%s\n' "$(meson --version)" 1.7.0 | sort -V | head -1)" != 1.7.0 ]; then
    if [ ! -d "meson-$MESON" ]; then
        fetch "https://github.com/mesonbuild/meson/releases/download/$MESON/meson-$MESON.tar.gz" \
            "$MESON_SHA" "meson-$MESON.tar.gz"
        tar xzf "meson-$MESON.tar.gz"
    fi
    MESON_CMD="python3 $WORK/meson-$MESON/meson.py"
fi

SRC=mesa-$MESA
rm -rf "$SRC"
tar xJf mesa.tar.xz
# Reading an image another context wrote but did not flush waited for that
# context without limit; Firefox's WebGL readback hung for good that way.
patch -d "$SRC" -p1 < "$OLDPWD/zink-readback-deadlock.patch"
# Without DRI3 in the X server, a compositor's window textures stayed empty.
patch -d "$SRC" -p1 < "$OLDPWD/kopper-pixmap-without-dri3.patch"
# Waiting for the next picture (glXWaitForMscOML) missed its event when
# another thread used the X connection meanwhile, and waited for good.
patch -d "$SRC" -p1 < "$OLDPWD/kopper-notify-msc-serial.patch"

FLAGS="'--target=aarch64-linux-gnu', '--sysroot=$SYSROOT'"
cat > debian-arm64.ini <<INI
[binaries]
c = ['$BIN/clang', $FLAGS]
cpp = ['$BIN/clang++', $FLAGS]
ar = '$BIN/llvm-ar'
strip = '$BIN/llvm-strip'
pkg-config = 'pkg-config'

[built-in options]
c_link_args = ['-fuse-ld=lld']
cpp_link_args = ['-fuse-ld=lld']

[properties]
sys_root = '$SYSROOT'
pkg_config_libdir = ['$SYSROOT/usr/lib/aarch64-linux-gnu/pkgconfig', '$SYSROOT/usr/share/pkgconfig']

[host_machine]
system = 'linux'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
INI

# The prefix is Debian's, so the build reads Debian's driver configuration
# (/usr/share/drirc.d) and looks for its drivers where they are installed.
$MESON_CMD setup "$SRC/build" "$SRC" --cross-file debian-arm64.ini \
    -Dbuildtype=release -Db_ndebug=true \
    -Dprefix=/usr -Dlibdir=local/lib/virtola/mesa -Dsysconfdir=/etc \
    -Dplatforms=x11 -Dgallium-drivers=zink -Dvulkan-drivers= -Dvulkan-layers= \
    -Dglx=dri -Dglx-direct=true -Degl=enabled -Dgbm=enabled -Dglvnd=enabled \
    -Dopengl=true -Dgles1=disabled -Dgles2=enabled \
    -Dllvm=disabled -Dvalgrind=disabled -Dlibunwind=disabled -Dlmsensors=disabled \
    -Dzstd=enabled -Dexpat=enabled -Dxmlconfig=enabled \
    -Dgallium-va=disabled -Dgallium-rusticl=false -Dteflon=false -Dvideo-codecs= \
    -Dtools= -Dbuild-tests=false
ninja -C "$SRC/build"
rm -rf stage
DESTDIR=$WORK/stage ninja -C "$SRC/build" install >/dev/null

cd "$OLDPWD"
LIB=$WORK/stage/$GUEST_DIR
rm -rf "$OUT"
mkdir -p "$OUT/dri" "$OUT/gbm"
for f in libGLX_mesa.so.0 libEGL_mesa.so.0 libgbm.so.1 "libgallium-$MESA.so" \
         dri/zink_dri.so gbm/dri_gbm.so; do
    "$BIN/llvm-strip" -o "$OUT/$f" "$(readlink -f "$LIB/$f")"
done
du -sh "$OUT"
echo "Built Mesa $MESA (Zink) into $OUT"
