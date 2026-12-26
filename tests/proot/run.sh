#!/bin/sh
# Builds proot for the host from the same source and patches as
# native/proot/build.sh and runs checks.py in it as fake root. Needs a C
# compiler, curl, unzip and libtalloc (the library; its header comes from
# the pinned talloc release). WORK may name a directory to keep downloads in.
set -eu
cd "$(dirname "$0")"
TESTS=$PWD
PATCHES=$PWD/../../native/proot
# Versions and checksums: taken from build.sh, so both build the same.
eval "$(grep -E '^(PROOT|PROOT_SHA|TALLOC|TALLOC_SHA)=' "$PATCHES/build.sh")"

out=$(mktemp -d)
# The tests leave a directory closed to its owner.
trap 'chmod -R u+rwx "$out"; rm -rf "$out"' EXIT
WORK=${WORK:-$out}

fetch() { # <url> <file> <sha256>
    [ -e "$WORK/$2" ] || curl -fsSL --retry 3 -o "$WORK/$2.part" "$1"
    [ -e "$WORK/$2" ] || mv "$WORK/$2.part" "$WORK/$2"
    echo "$3  $WORK/$2" | sha256sum -c --quiet
}
fetch "https://github.com/termux/proot/archive/v$PROOT.zip" proot.zip "$PROOT_SHA"
fetch "https://www.samba.org/ftp/talloc/talloc-$TALLOC.tar.gz" talloc.tar.gz "$TALLOC_SHA"

cd "$out"
unzip -q "$WORK/proot.zip"
SRC=$out/proot-$PROOT
# The same order as build.sh.
for p in $(grep -oE '< [a-z0-9-]+\.patch' "$PATCHES/build.sh" | cut -c3-); do
    patch -s -d "$SRC" -p1 < "$PATCHES/$p"
done
mkdir include lib
tar -xzf "$WORK/talloc.tar.gz" -C include --strip-components=1 "talloc-$TALLOC/talloc.h"
talloc=$(ldconfig -p | grep -o '/[^ ]*/libtalloc\.so\.2$' | head -1)
[ -n "$talloc" ] || { echo "libtalloc.so.2 not found"; exit 1; }
ln -s "$talloc" lib/libtalloc.so

CFLAGS="-Wno-error=implicit-function-declaration" \
CPPFLAGS="-I$out/include -DARG_MAX=131072 -DVERSION=\\\"$PROOT\\\"" \
LDFLAGS="-L$out/lib" \
make -s -C "$SRC/src" -j"$(nproc)" proot loader/loader HAS_LOADER_32BIT= GIT=false >/dev/null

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
