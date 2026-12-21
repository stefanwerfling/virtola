#!/bin/sh
# Builds proot, which runs every machine, from Termux's sources: the same
# version (5.1.107.105) the app shipped as Termux's prebuilt binary, with three
# changes. proot stops a machine's process for each syscall it may have to
# translate, and each stop costs tens of microseconds:
# - seccomp-ioctl.patch: it only handles a few terminal and network ioctl(2)
#   requests, but GPU drivers issue thousands per second (Turnip, through
#   /dev/kgsl-3d0). The seccomp filter now looks at the request and lets all
#   others run unstopped.
# - socket-fd-range.patch: it only translates the messages (sendmsg(2),
#   recvmsg(2) and the like) on sockets made with socket(2) and their
#   accepted connections, but programs that talk to themselves through
#   socketpair(2) send thousands per second (Firefox: some 1500, each frame
#   crossing several threads). Those sockets now get descriptors from 512
#   up, and the seccomp filter lets the messages on all others through.
#   Unix domain stream sockets only need what they send looked at (the
#   credentials), so they stay below 768, and only from there on is what a
#   socket receives too: X clients read every reply and event with
#   recvmsg(2). With Firefox animating, proot stops the machine's processes
#   some 140 instead of 1800 times per second (S23); Firefox shows 55-58
#   instead of 51-56 frames per second with 65-80 % instead of ~100 % CPU.
#   Credentials sent on a socketpair(2) (SCM_CREDENTIALS) aren't adjusted to
#   the fake user anymore, nor on any socket of a program that limits itself
#   to fewer than 513 open files (PulseAudio did: guest/etc/pulse/
#   daemon.conf.d); the peer address a Unix domain stream socket reports to
#   recvfrom(2) is a host path.
# - seccomp-prctl.patch: of prctl(2) it only handles a few options, but
#   programs name every thread they start with PR_SET_NAME (Firefox a few
#   per second while it plays a video). The filter looks at the option, like
#   at ioctl requests.
#
# Installs into the app's native libraries (Android only runs app files from
# there, named lib*.so):
#   libproot.so         proot
#   libproot-loader.so  its loader (proot carries addresses from it)
# libtalloc.so and libandroid-shmem.so stay Termux's prebuilt libraries.
#
# Needs the Android NDK (clang, lld, llvm-objcopy), curl, make, python3.
set -eu
cd "$(dirname "$0")"

NDK=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* | sort -V | tail -1)}
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
WORK=$PWD/.build
LIBS=../../android/app/src/main/jniLibs/arm64-v8a

PROOT=5.1.107.105
PROOT_SHA=d41ccba799f2998b19f13b89cf1bcc756cdd1f264f8d74f41fbf6bcf77990971
TALLOC=2.5.0
TALLOC_SHA=912afa237510ae542a7733998eb18a12bcda35ab6729c8e2ddb43e8d0ebab007

fetch() { # <url> <file> <sha256>
    [ -e "$WORK/$2" ] || curl -fL --retry 3 -o "$WORK/$2.part" "$1"
    [ -e "$WORK/$2" ] || mv "$WORK/$2.part" "$WORK/$2"
    echo "$3  $WORK/$2" | sha256sum -c --quiet
}

mkdir -p "$WORK"
fetch "https://github.com/termux/proot/archive/v$PROOT.zip" proot.zip "$PROOT_SHA"
fetch "https://www.samba.org/ftp/talloc/talloc-$TALLOC.tar.gz" talloc.tar.gz "$TALLOC_SHA"

SRC=$WORK/proot-$PROOT
rm -rf "$SRC" "$WORK/include" "$WORK/lib"
(cd "$WORK" && unzip -q proot.zip)
patch -d "$SRC" -p1 < seccomp-ioctl.patch
patch -d "$SRC" -p1 < socket-fd-range.patch
patch -d "$SRC" -p1 < seccomp-prctl.patch

# Only talloc's header is needed; proot links against the shipped library.
mkdir -p "$WORK/include" "$WORK/lib"
tar -xzf "$WORK/talloc.tar.gz" -C "$WORK/include" --strip-components=1 "talloc-$TALLOC/talloc.h"
cp "$LIBS/libtalloc.so" "$LIBS/libandroid-shmem.so" "$WORK/lib/"

# Termux builds for Android 7 (API 24) with these flags, see
# termux-packages/packages/proot/build.sh. The loader stays a separate file
# (PROOT_UNBUNDLE_LOADER); the app passes its path in PROOT_LOADER.
# CPPFLAGS and LDFLAGS go through the environment: on make's command line
# they would replace what the makefile adds (-ltalloc, -D_GNU_SOURCE, ...).
# ashmem_memfd.c misses <string.h>, an error with newer clang.
CFLAGS="-Wno-error=implicit-function-declaration" \
CPPFLAGS="-I$WORK/include -DARG_MAX=131072 -DVERSION=\\\"$PROOT\\\"" \
LDFLAGS="-L$WORK/lib" \
make -C "$SRC/src" -j"$(nproc)" proot loader/loader \
    CC="$BIN/clang --target=aarch64-linux-android24" STRIP="$BIN/llvm-strip" \
    OBJCOPY="$BIN/llvm-objcopy" OBJDUMP="$BIN/llvm-objdump" \
    PROOT_WITH_LIBANDROID_SHMEM=true PROOT_UNBUNDLE_LOADER=/nonexistent \
    HAS_LOADER_32BIT= GIT=false

# The APK only packages files named lib*.so, so proot must ask for
# libtalloc.so rather than its soname libtalloc.so.2 (same length, padded).
python3 - "$SRC/src/proot" "$LIBS/libproot.so" <<'PY'
import sys
data = open(sys.argv[1], 'rb').read()
assert data.count(b'libtalloc.so.2\0') == 1
open(sys.argv[2], 'wb').write(data.replace(b'libtalloc.so.2\0', b'libtalloc.so\0\0\0'))
PY
"$BIN/llvm-strip" "$LIBS/libproot.so"
cp "$SRC/src/loader/loader" "$LIBS/libproot-loader.so"
"$BIN/llvm-strip" "$LIBS/libproot-loader.so"
chmod 755 "$LIBS/libproot.so" "$LIBS/libproot-loader.so"
echo "Built $LIBS/libproot.so and $LIBS/libproot-loader.so"
