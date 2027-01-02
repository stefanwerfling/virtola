#!/bin/sh
# Builds proot, which runs every machine, from our fork in third_party/proot:
# Termux's proot 5.1.107.105 with our changes as commits on it (git log
# third_party/proot). talloc, its one library, is built from third_party/
# talloc and linked in statically, so nothing is downloaded and no prebuilt
# library ships. Our changes (each commit says why, with measurements):
# - seccomp: ioctl(2) requests, socket messages and prctl(2) options that
#   proot doesn't handle run unstopped (GPU drivers, Firefox).
# - fake_id0: file owners by fsuid, faked ids in /proc/PID/status,
#   supplementary groups, prctl(PR_SET_KEEPCAPS): root daemons (polkit,
#   aptkit) see who calls them, setpriv(1) works.
# - fake_id0: stat(2) and the like made at the syscall's entry, one stop
#   instead of two (PROOT_NO_STAT_AT_ENTER=1 turns it off).
# - tracee: a short poll for the next stop instead of sleeping in
#   waitpid(2) (PROOT_SPIN_US, 0 turns it off).
# - syscall: clone3(2) refused with ENOSYS, the C library falls back to
#   clone(2) (from DroidNative's fork).
#
# Installs into the app's native libraries (Android only runs app files from
# there, named lib*.so):
#   libproot.so         proot
#   libproot-loader.so  its loader (proot carries addresses from it)
#
# Needs the Android NDK (clang, lld, llvm-objcopy) and make.
set -eu
cd "$(dirname "$0")"

NDK=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* | sort -V | tail -1)}
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
WORK=$PWD/.build
LIBS=../../android/app/src/main/jniLibs/arm64-v8a
THIRD=$(cd ../../third_party && pwd)
CC="$BIN/clang --target=aarch64-linux-android24"
VERSION="5.1.107.105-virtola-$(git -C "$THIRD/proot" log -1 --format=%h -- . 2>/dev/null || echo local)"

# make builds inside the tree; a copy keeps third_party clean.
SRC=$WORK/proot
rm -rf "$SRC" "$WORK/talloc"
mkdir -p "$WORK/talloc"
cp -a "$THIRD/proot" "$SRC"

$CC -c -O2 -fPIC -I"$THIRD/talloc" "$THIRD/talloc/talloc.c" -o "$WORK/talloc/talloc.o"
"$BIN/llvm-ar" rcs "$WORK/talloc/libtalloc.a" "$WORK/talloc/talloc.o"

# Termux builds for Android 7 (API 24) with these flags, see
# termux-packages/packages/proot/build.sh, but without libandroid-shmem:
# it only serves --sysvipc, which the app doesn't use. The loader stays a
# separate file (PROOT_UNBUNDLE_LOADER); the app passes its path in
# PROOT_LOADER. CPPFLAGS and LDFLAGS go through the environment: on make's
# command line they would replace what the makefile adds (-ltalloc,
# -D_GNU_SOURCE, ...). With only libtalloc.a in -L, -ltalloc links it in.
# ashmem_memfd.c misses <string.h>, an error with newer clang.
CFLAGS="-Wno-error=implicit-function-declaration" \
CPPFLAGS="-I$THIRD/talloc -DARG_MAX=131072 -DVERSION=\\\"$VERSION\\\"" \
LDFLAGS="-L$WORK/talloc" \
make -C "$SRC/src" -j"$(nproc)" proot loader/loader \
    CC="$CC" STRIP="$BIN/llvm-strip" \
    OBJCOPY="$BIN/llvm-objcopy" OBJDUMP="$BIN/llvm-objdump" \
    PROOT_UNBUNDLE_LOADER=/nonexistent HAS_LOADER_32BIT= GIT=false

"$BIN/llvm-strip" -o "$LIBS/libproot.so" "$SRC/src/proot"
"$BIN/llvm-strip" -o "$LIBS/libproot-loader.so" "$SRC/src/loader/loader"
chmod 755 "$LIBS/libproot.so" "$LIBS/libproot-loader.so"
echo "Built $LIBS/libproot.so and $LIBS/libproot-loader.so ($VERSION)"
