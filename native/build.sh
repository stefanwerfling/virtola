#!/bin/sh
# Builds the libraries Virtola preloads into machines (Debian arm64) and
# installs them into the guest files the app copies into every machine:
#   libvirtola-camera.so  the phone's cameras as /dev/video0 and /dev/video1
#   libvirtola-usb.so     USB devices shared from Android, for libusb
#   libvirtola-gamepad.so the phone's game controllers as /dev/input/event1NN
#   libvirtola-gl.so      works around Mesa bugs with the phone's GPU
#   va/virtola_drv_video.so  a VA-API driver decoding video on the phone's
#                         hardware through the app (VideoBridge.kt)
#   ../../bin/virtola-gpu-probe  a program telling whether Vulkan works on the
#                         phone's GPU, run before a machine boots (GpuBridge.kt)
# and, for Android itself:
#   libvirtola-serial.so  the program the app runs for each serial port of a
#                         machine (an executable; Android only runs app files
#                         from the library directory, named lib*.so)
#   libvirtola-display.so the app's JNI library for the X screen in a
#                         hardware buffer (HardwareScreen.kt)
#   libvirtola-video.so   the app's JNI library writing decoded pictures into
#                         the VA-API driver's surfaces (VideoBridge.kt)
#
# Needs the Android NDK (for clang and lld). The glibc, kernel and libva
# headers come from Debian packages matching the machine image, downloaded
# once into a local sysroot.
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
libv/libva/libva-dev_2.22.0-3_arm64.deb 578baf0cef67d9b99fc94f7d2c570287859ef67eacbcc0e3bff6afc91e1af755
v/vulkan-loader/libvulkan-dev_1.4.309.0-1_arm64.deb 3244f0422d3c5cf14f5d13bc48a0cae7786d94ea0ceff22414c094388666e70d
"

# Each package once; a package added later is fetched into an existing sysroot.
mkdir -p "$SYSROOT/debs"
echo "$PACKAGES" | while read -r p sha; do
    [ -n "$p" ] || continue
    f=$SYSROOT/debs/${p##*/}
    [ -e "$f" ] && continue
    curl -sSfL -o "$f.part" "$POOL/$p"
    echo "$sha  $f.part" | sha256sum -c --quiet || { rm -f "$f.part"; exit 1; }
    dpkg-deb -x "$f.part" "$SYSROOT"
    mv "$f.part" "$f"
done

build() { # <path under $OUT> <source>...
    lib=$1
    shift
    mkdir -p "$(dirname "$OUT/$lib")"
    "$BIN/clang" --target=aarch64-linux-gnu --sysroot="$SYSROOT" -fuse-ld=lld \
        -isystem "$SYSROOT/usr/include/aarch64-linux-gnu" \
        -O2 -fPIC -shared -nostdlib -fvisibility=hidden -U_FORTIFY_SOURCE \
        -Wall -Wextra -Werror \
        -Wl,-soname,"$(basename "$lib")" -Wl,--as-needed -Wl,-z,defs \
        -o "$OUT/$lib" "$@" \
        "$SYSROOT/usr/lib/aarch64-linux-gnu/libc.so.6" \
        "$SYSROOT/usr/lib/aarch64-linux-gnu/libc_nonshared.a"
    "$BIN/llvm-strip" "$OUT/$lib"
    echo "Built $OUT/$lib"
}

build libvirtola-camera.so camera/virtola-camera.c
build libvirtola-usb.so usb/virtola-usb.c
build libvirtola-gamepad.so gamepad/virtola-gamepad.c
build libvirtola-gl.so gl/virtola-gl.c
# libva looks for <name>_drv_video.so (LIBVA_DRIVER_NAME, LIBVA_DRIVERS_PATH
# in GpuBridge.kt).
build va/virtola_drv_video.so va/virtola-va.c va/av1.c va/h264.c va/hevc.c

# A program, not a library: glibc's start files instead of -shared; it
# loads libvulkan.so.1 itself, so it starts even where there is none.
lib=$SYSROOT/usr/lib/aarch64-linux-gnu
"$BIN/clang" --target=aarch64-linux-gnu --sysroot="$SYSROOT" -fuse-ld=lld \
    -isystem "$SYSROOT/usr/include/aarch64-linux-gnu" \
    -O2 -fPIE -pie -nostdlib -U_FORTIFY_SOURCE -Wall -Wextra -Werror \
    -Wl,-dynamic-linker,/lib/ld-linux-aarch64.so.1 -Wl,-z,defs \
    -o "$OUT/../../bin/virtola-gpu-probe" \
    "$lib/Scrt1.o" "$lib/crti.o" gpu/virtola-gpu-probe.c "$lib/libc.so.6" "$lib/libc_nonshared.a" "$lib/crtn.o"
"$BIN/llvm-strip" "$OUT/../../bin/virtola-gpu-probe"
echo "Built $OUT/../../bin/virtola-gpu-probe"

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

"$BIN/aarch64-linux-android26-clang" -O2 -Wall -Wextra -Werror -fPIC -shared \
    -Wl,-soname,libvirtola-video.so -Wl,-z,defs \
    -o "$JNI/libvirtola-video.so" video/virtola-video.c
"$BIN/llvm-strip" "$JNI/libvirtola-video.so"
echo "Built $JNI/libvirtola-video.so"
