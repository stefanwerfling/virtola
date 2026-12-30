#!/bin/sh
# Builds Mesa's Turnip (Vulkan for Adreno GPUs) for machines (Debian arm64),
# talking to the phone's GPU through /dev/kgsl-3d0 as Android's own driver
# does. Debian's Turnip only knows the Linux kernel's msm driver, which
# phones do not have. With Mesa's Zink (already in Debian) on top, OpenGL in
# the machine runs on the GPU directly instead of through the virgl server.
# Eight changes to Mesa, wsi-sw-damage.patch, bo-reuse.patch,
# kgsl-display.patch, wsi-wait-gpu.patch, gmem-store.patch,
# ubwc-flag-hint.patch, ir3-shared-limit.patch and sparse-image2d.patch: see
# there and below.
#
# Installs into the guest files the app copies into every machine:
#   usr/local/lib/virtola/libvulkan_virtola_turnip.so
#   usr/share/vulkan/icd.d/virtola_turnip.json (the Vulkan loader's entry)
#
# And, built a second time for Android, into the app's native libraries:
#   libvirtola-turnip.so  for the X server, which copies frames into windows
#                         and the screen with it (xserver: hw/vfb/vfbgpu.c)
#
# Needs the Android NDK (clang, lld), curl, ninja, pkg-config, python3 with
# mako, yaml and packaging, bison, flex and glslangValidator (Debian/Ubuntu:
# glslang-tools); meson is fetched if missing.
set -eu
cd "$(dirname "$0")"

NDK=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* | sort -V | tail -1)}
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
WORK=$PWD/.build
SYSROOT=$WORK/sysroot
GUEST=../../android/app/src/main/assets/guest
OUT=$GUEST/usr/local/lib/virtola/libvulkan_virtola_turnip.so
ICD=$GUEST/usr/share/vulkan/icd.d/virtola_turnip.json
LIBS=../../android/app/src/main/jniLibs/arm64-v8a
# As the X server (../xserver).
ANDROID_API=26

# The release of ../mesa (Zink), so both come from one Mesa.
MESA=26.1.6
MESA_SHA=5296b88a0f1e012e2cb9ada150a2bbadf728ca81e5a4fb2ab43c83a4d2158606
MESON=1.7.2
# Of meson-$MESON.tar.gz; its release signature (Eli Schwartz, subkey
# 60411304C09D36628340EEFFCEB167EFB5722BD6) checked when pinned.
MESON_SHA=4d40d63aa748a9c139cc41ab9bffe43edd113c5639d78bde81544ca955aea890
# Turnip compiles its own shaders with glslang, and Mesa 26.1 needs 12.2 or
# newer; built here if the host's is older. 14.3 is the newest that builds
# with CMake 3.22 (Ubuntu 22.04). Of the tag's source archive on GitHub.
GLSLANG=14.3.0
GLSLANG_SHA=be6339048e20280938d9cb399fcdd06e04f8654d43e170e8cce5a56c9a754284

# Headers and libraries to build against, from the Debian release machines
# run (trixie, arm64): <pool path> <sha256>.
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
libd/libdrm/libdrm-dev_2.4.124-2_arm64.deb 7871c74757d8d000c900dbbdb0e81a2665893fcab1704b6019953529bb4c0f4a
libd/libdrm/libdrm2_2.4.124-2_arm64.deb b535506630bb6a9a616bc07caf3b29915f980d8c3437852fb96ea64fb1a8a3f8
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

glslang_version() {
    "$1" --version 2>/dev/null | sed -n 's/^Glslang Version: [0-9]*:\([0-9.]*\).*/\1/p'
}
GLSLANG_OK=$(command -v glslangValidator || true)
if [ -n "$GLSLANG_OK" ] && [ "$(printf '%s\n' "$(glslang_version "$GLSLANG_OK")" 12.2 | sort -V | head -1)" != 12.2 ]; then
    GLSLANG_OK=
fi
if [ -z "$GLSLANG_OK" ]; then
    if [ ! -x "glslang-$GLSLANG/bin/glslangValidator" ]; then
        fetch "https://github.com/KhronosGroup/glslang/archive/refs/tags/$GLSLANG.tar.gz" \
            "$GLSLANG_SHA" "glslang-$GLSLANG.tar.gz"
        rm -rf "glslang-$GLSLANG"
        tar xzf "glslang-$GLSLANG.tar.gz"
        cmake -S "glslang-$GLSLANG" -B "glslang-$GLSLANG/build" -DCMAKE_BUILD_TYPE=Release \
            -DENABLE_OPT=OFF -DENABLE_HLSL=OFF -DGLSLANG_TESTS=OFF -DBUILD_SHARED_LIBS=OFF
        cmake --build "glslang-$GLSLANG/build" --target glslang-standalone -j"$(nproc)"
        mkdir -p "glslang-$GLSLANG/bin"
        cp "glslang-$GLSLANG/build/StandAlone/glslang" "glslang-$GLSLANG/bin/glslangValidator"
    fi
    PATH=$WORK/glslang-$GLSLANG/bin:$PATH
fi

SRC=mesa-$MESA
rm -rf "$SRC"
tar xJf mesa.tar.xz
# Without MIT-SHM (machines have no SysV shared memory), send only the part
# of each frame that changed to the X server, not the whole window.
patch -d "$SRC" -p1 < "$OLDPWD/wsi-sw-damage.patch"
# Keep freed memory for a moment and hand it out again: Debian's Zink
# allocates and frees two 4 MiB buffers per WebGL frame, past its own cache.
patch -d "$SRC" -p1 < "$OLDPWD/bo-reuse.patch"
# With libdrm (see below) Turnip offers VK_KHR_display, which its KGSL
# backend refused outright; now it just finds no displays.
patch -d "$SRC" -p1 < "$OLDPWD/kgsl-display.patch"
# Kernels before 6.0 cannot attach the render fence to a dma-buf, and KGSL
# Turnip has no other implicit sync: WSI waits for the GPU before presenting,
# in X11's present thread so the app can already record the next frame.
patch -d "$SRC" -p1 < "$OLDPWD/wsi-wait-gpu.patch"
# Store what a render pass drew in GMEM even when told not to, as drawing
# straight to memory does: Debian's Zink drops depth between the parts of a
# split render pass, which left stale tiles in Firefox.
patch -d "$SRC" -p1 < "$OLDPWD/gmem-store.patch"
# Set the UBWC flag hint on the a740 as Android's driver does: the register
# is shared by all GPU clients, and with Turnip clearing it, copies of
# compressed images now and then read zeros. TU_UBWC_FLAG_HINT=0|1 overrides
# it, as the right value depends on the phone's driver (GpuProbe tests it).
# Also adds Mesa main's missing break after it.
patch -d "$SRC" -p1 < "$OLDPWD/ubwc-flag-hint.patch"
# A compute shader with more shared memory than the GPU has (past what the
# device reports) made the compiler end the whole process with exit(1);
# pipeline creation now fails with VK_ERROR_UNKNOWN instead. Switch
# emulators hit this with games written for a GPU with more of it.
patch -d "$SRC" -p1 < "$OLDPWD/ir3-shared-limit.patch"
# Sparse residency for 2D images only came with A750's UBWC flag, which a
# sparse resident image does not use; VIRTOLA_TU_SPARSE_IMAGE2D=1 offers it
# on the a740 too (Switch emulators back huge texture arrays with it).
patch -d "$SRC" -p1 < "$OLDPWD/sparse-image2d.patch"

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

# msm next to kgsl: with kgsl alone, Mesa leaves out libdrm and with it
# the DRI3 half of its X11 WSI, so Vulkan could only present by copying.
# Machines have libdrm; at run time Turnip still finds only KGSL.
$MESON_CMD setup "$SRC/build" "$SRC" --cross-file debian-arm64.ini \
    -Dbuildtype=release -Db_ndebug=true \
    -Dplatforms=x11 -Dvulkan-drivers=freedreno -Dfreedreno-kmds=kgsl,msm \
    -Dgallium-drivers= -Dopengl=false -Dglx=disabled -Degl=disabled -Dgbm=disabled \
    -Dgles1=disabled -Dgles2=disabled -Dllvm=disabled -Dvalgrind=disabled \
    -Dlibunwind=disabled -Dlmsensors=disabled -Dzstd=disabled -Dexpat=disabled \
    -Dxmlconfig=disabled -Dxlib-lease=disabled -Dvideo-codecs= -Dvulkan-layers= \
    -Dtools= -Dbuild-tests=false
ninja -C "$SRC/build" src/freedreno/vulkan/libvulkan_freedreno.so \
    src/freedreno/vulkan/freedreno_icd.armv8.json

# For Android, without WSI or Android's platform layer: the X server
# only copies between dma-bufs. android/ stands in for the platform parts
# Mesa still uses on Android (see android/stubs.c).
SHIM=$OLDPWD/android
"$BIN/clang" --target=aarch64-linux-android$ANDROID_API -O2 -fPIC -fvisibility=hidden \
    -c "$SHIM/stubs.c" -o android-stubs.o
"$BIN/llvm-ar" rcs libandroid-stubs.a android-stubs.o
cat > android-arm64.ini <<INI
[binaries]
c = ['$BIN/clang', '--target=aarch64-linux-android$ANDROID_API']
cpp = ['$BIN/clang++', '--target=aarch64-linux-android$ANDROID_API']
ar = '$BIN/llvm-ar'
strip = '$BIN/llvm-strip'
pkg-config = '/bin/false'

[built-in options]
c_args = ['-I$SHIM', '-idirafter', '$WORK/$SRC/include/android_stub']
cpp_args = ['-I$SHIM', '-idirafter', '$WORK/$SRC/include/android_stub']
c_link_args = ['-llog', '-lsync', '$WORK/libandroid-stubs.a']
cpp_link_args = ['-llog', '-lsync', '$WORK/libandroid-stubs.a', '-static-libstdc++']

[host_machine]
system = 'android'
cpu_family = 'aarch64'
cpu = 'armv8'
endian = 'little'
INI
$MESON_CMD setup "$SRC/build-android" "$SRC" --cross-file android-arm64.ini \
    -Dbuildtype=release -Db_ndebug=true \
    -Dplatforms= -Dvulkan-drivers=freedreno -Dfreedreno-kmds=kgsl \
    -Dgallium-drivers= -Dopengl=false -Dglx=disabled -Degl=disabled -Dgbm=disabled \
    -Dgles1=disabled -Dgles2=disabled -Dllvm=disabled -Dvalgrind=disabled \
    -Dlibunwind=disabled -Dlmsensors=disabled -Dzstd=disabled -Dexpat=disabled \
    -Dxmlconfig=disabled -Dvideo-codecs= -Dvulkan-layers= -Dandroid-libbacktrace=disabled \
    -Dtools= -Dbuild-tests=false
ninja -C "$SRC/build-android" src/freedreno/vulkan/libvulkan_freedreno.so

cd "$OLDPWD"
mkdir -p "$(dirname "$OUT")" "$(dirname "$ICD")" "$LIBS"
"$BIN/llvm-strip" -o "$LIBS/libvirtola-turnip.so" \
    "$WORK/$SRC/build-android/src/freedreno/vulkan/libvulkan_freedreno.so"
"$BIN/llvm-strip" -o "$OUT" "$WORK/$SRC/build/src/freedreno/vulkan/libvulkan_freedreno.so"
# The library path is the one inside the machine.
sed "s#\"library_path\": \"[^\"]*\"#\"library_path\": \"/usr/local/lib/virtola/libvulkan_virtola_turnip.so\"#" \
    "$WORK/$SRC/build/src/freedreno/vulkan/freedreno_icd.armv8.json" > "$ICD"
echo "Built $OUT, $ICD and $LIBS/libvirtola-turnip.so"
