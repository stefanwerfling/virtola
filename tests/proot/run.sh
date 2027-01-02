#!/bin/sh
# Builds proot for the host from our fork (third_party/proot) with talloc
# linked in (third_party/talloc), as native/proot/build.sh does for Android,
# and runs checks.py in it as fake root. Needs a C compiler and make.
set -eu
cd "$(dirname "$0")"
TESTS=$PWD
THIRD=$(cd ../../third_party && pwd)

out=$(mktemp -d)
# The tests leave a directory closed to its owner.
trap 'chmod -R u+rwx "$out"; rm -rf "$out"' EXIT

SRC=$out/proot
cp -a "$THIRD/proot" "$SRC"
mkdir "$out/talloc"
${CC:-cc} -c -O2 -fPIC -I"$THIRD/talloc" "$THIRD/talloc/talloc.c" -o "$out/talloc/talloc.o"
ar rcs "$out/talloc/libtalloc.a" "$out/talloc/talloc.o"

CFLAGS="-Wno-error=implicit-function-declaration" \
CPPFLAGS="-I$THIRD/talloc -DARG_MAX=131072 -DVERSION=\\\"host-test\\\"" \
LDFLAGS="-L$out/talloc" \
make -s -C "$SRC/src" -j"$(nproc)" proot loader/loader HAS_LOADER_32BIT= GIT=false >/dev/null
cd "$out"

# As the app runs it, roughly.
in_proot() {
    PROOT_LOADER=$SRC/src/loader/loader PROOT_TMP_DIR=$out \
        "$SRC/src/proot" -0 --link2symlink -r / -b /proc -b /dev -b "$out" "$@"
}

mkdir files
in_proot python3 -I "$TESTS/checks.py" "$out/files"

# stat(2) and the like, made by proot and by the kernel.
mkdir stat dumps
cases="python3 -I $TESTS/stat_cases.py"
in_proot $cases setup "$out/stat"
in_proot $cases dump "$out/stat" > dumps/proot.json
PROOT_NO_STAT_AT_ENTER=1 in_proot $cases dump "$out/stat" > dumps/kernel.json
in_proot $cases check "$out/stat"
python3 -I "$TESTS/stat_cases.py" compare dumps/proot.json dumps/kernel.json
