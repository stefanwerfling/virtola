#!/bin/sh
# Builds proot, which runs every machine, from Termux's sources: the same
# version (5.1.107.105) the app shipped as Termux's prebuilt binary, with
# nine changes. The first three, stat-at-enter.patch and spin-wait.patch are
# about speed: proot stops a machine's process for each syscall it may have to
# translate, and each stop costs tens of microseconds. The others are about who
# owns what and who may do what.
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
# - stat-owner-fsuid.patch: proot shows the files of the app's Android user
#   (all of them) as owned by whoever looks: by its saved uid. A root daemon
#   that switches its euid to a user to check what the user handed it saw
#   root instead: aptkit (Linux Mint's Update Manager and Software Manager)
#   refused the user's terminal and debconf socket, and nothing installed.
#   Now it is the uid files are accessed as (fsuid, which follows euid);
#   setuid programs get fsuid 0 on execve as on Linux, so that sudo still
#   finds /etc/sudoers owned by root.
# - proc-status.patch: /proc/PID/status showed the app's Android uid and gid
#   for every process. polkit and aptkit take the user of who calls them from
#   there, so they saw an unknown user. Opening the file of a process of the
#   same proot now opens a copy with the ids it pretends to have.
# - groups.patch: proot didn't emulate supplementary groups: every process
#   had the app's Android ones, and setgroups(2) did nothing. The user was
#   never really in group sudo, so polkit, which gets a D-Bus caller's
#   groups from the bus (SO_PEERGROUPS), refused it. setgroups(2) and
#   getgroups(2) now keep a list per process (once it calls setgroups(2),
#   as su, runuser and daemons do through initgroups(3); until then the
#   host's groups as before), and SO_PEERGROUPS and /proc/PID/status
#   report it.
# - stat-at-enter.patch: fake root (the owner) and --link2symlink (the
#   number of links) adjusted what stat(2) reports at the syscall's exit,
#   a second stop per call. Programs make many: Linux Mint's Software
#   Manager some 750000 while it builds its cache, which took 82 s. proot
#   now makes newfstatat(2), fstat(2) and statx(2) itself when it stops the
#   process at the syscall's entry, on the path it has just translated,
#   adjusts the result, writes it to the process and skips the syscall:
#   one stop instead of two. Paths under /proc are left to the kernel.
#   PROOT_NO_STAT_AT_ENTER=1 turns it off, to compare. fstat(2) of a hard
#   link that --link2symlink fakes now reports its links as stat(2) does.
# - spin-wait.patch: between two stops proot slept in waitpid(2), so the
#   kernel had to wake it up for each, often on a CPU that had gone idle,
#   and then wake the process again: that cost more than the stop itself.
#   While stops come within 200 us of each other, proot now polls for the
#   next one instead, and sleeps once one doesn't. The Software Manager's
#   cache took 36-38 instead of 84-85 s (S23, with stat-at-enter.patch),
#   with 55 instead of 90 s of CPU; a process that stops now and then costs
#   no more CPU than before. PROOT_SPIN_US sets the time, 0 turns it off.
# - keep-caps.patch: Android locks the keep-capabilities flag of app
#   processes, so prctl(PR_SET_KEEPCAPS) failed with EPERM. setpriv(1)
#   needs it to drop to a user, and man-db's trigger runs mandb that way:
#   "setpriv: keep process capabilities failed" at every install. Under
#   fake root proot now keeps the flag itself, as it keeps the fake
#   capabilities that depend on it.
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
patch -d "$SRC" -p1 < stat-owner-fsuid.patch
patch -d "$SRC" -p1 < proc-status.patch
patch -d "$SRC" -p1 < groups.patch
patch -d "$SRC" -p1 < stat-at-enter.patch
patch -d "$SRC" -p1 < spin-wait.patch
patch -d "$SRC" -p1 < keep-caps.patch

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
