#!/bin/sh
# Builds the libraries Virtola preloads into machines (Debian arm64) and
# installs them into the guest files the app copies into every machine:
#   libvirtola-camera.so  the phone's cameras as /dev/video0 and /dev/video1
#   libvirtola-usb.so     USB devices shared from Android, for libusb
#   libvirtola-gl.so      works around Mesa bugs with the phone's GPU
# and, for Android itself:
#   libvirtola-serial.so  the program the app runs for each serial port of a
#                         machine (an executable; Android only runs app files
#                         from the library directory, named lib*.so)
#   libvirtola-display.so the app's JNI library for the X screen in a
#                         hardware buffer (HardwareScreen.kt)
#
# Needs the Android NDK (for clang and lld). The glibc and kernel headers
# come from Debian packages matching the machine image, downloaded once
# into a local sysroot.
set -eu
cd "$(dirname "$0")"

NDK=${ANDROID_NDK_HOME:-$(ls -d "$HOME"/Android/Sdk/ndk/* | sort -V | tail -1)}
BIN=$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
SYSROOT=${SYSROOT:-$PWD/.sysroot}
OUT=../android/app/src/main/assets/guest/usr/local/lib/virtola

POOL=https://deb.debian.org/debian/pool/main
# <pool path> <sha256>, the sums as in Debian's package indices.
PACKAGES="
g/glibc/libc6_2.41-12+deb13u6_arm64.deb ebcfd639bfc151e63d4826ea573aebc2a1cda2e0558b544fe712ea0fbd58ac30
g/glibc/libc6-dev_2.41-12+deb13u6_arm64.deb 8d673c98e7eace49037a0133dbb17dd0387ce7d23bee6d9b717df0c4f0e04a77
l/linux/linux-libc-dev_6.12.95-1~bpo12+1_all.deb 92b5dbdfb468b91d129e56cc0f361f3efbf16bf7aabf8db997b69e0d80482280
"

if [ ! -e "$SYSROOT/usr/include/linux/videodev2.h" ]; then
    mkdir -p "$SYSROOT/debs"
    echo "$PACKAGES" | while read -r p sha; do
        [ -n "$p" ] || continue
        f=$SYSROOT/debs/${p##*/}
        curl -sSfL -o "$f" "$POOL/$p"
        echo "$sha  $f" | sha256sum -c --quiet || { rm -f "$f"; exit 1; }
        dpkg-deb -x "$f" "$SYSROOT"
    done
fi

build() { # <name> <source>
    "$BIN/clang" --target=aarch64-linux-gnu --sysroot="$SYSROOT" -fuse-ld=lld \
        -isystem "$SYSROOT/usr/include/aarch64-linux-gnu" \
        -O2 -fPIC -shared -nostdlib -fvisibility=hidden -U_FORTIFY_SOURCE \
        -Wall -Wextra -Werror \
        -Wl,-soname,"$1" -Wl,--as-needed -Wl,-z,defs \
        -o "$OUT/$1" "$2" \
        "$SYSROOT/usr/lib/aarch64-linux-gnu/libc.so.6" \
        "$SYSROOT/usr/lib/aarch64-linux-gnu/libc_nonshared.a"
    "$BIN/llvm-strip" "$OUT/$1"
    echo "Built $OUT/$1"
}

build libvirtola-camera.so camera/virtola-camera.c
build libvirtola-usb.so usb/virtola-usb.c
build libvirtola-gl.so gl/virtola-gl.c

# For Android, not the machine.
JNI=../android/app/src/main/jniLibs/arm64-v8a
"$BIN/aarch64-linux-android30-clang" -O2 -Wall -Wextra -Werror -fPIE -pie \
    -o "$JNI/libvirtola-serial.so" serial/virtola-serial.c
"$BIN/llvm-strip" "$JNI/libvirtola-serial.so"
echo "Built $JNI/libvirtola-serial.so"

"$BIN/aarch64-linux-android26-clang" -O2 -Wall -Wextra -Werror -fPIC -shared \
    -Wl,-soname,libvirtola-display.so -Wl,-z,defs \
    -o "$JNI/libvirtola-display.so" display/virtola-display.c -landroid -lnativewindow -lEGL -lGLESv2
"$BIN/llvm-strip" "$JNI/libvirtola-display.so"
echo "Built $JNI/libvirtola-display.so"
