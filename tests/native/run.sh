#!/bin/sh
# Builds and runs the native tests on the host, with the address and
# undefined behaviour sanitizers (test_*.c; test_*.sh build their own).
# CC may name the compiler (default cc).
set -e
cd "$(dirname "$0")"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT
for test in test_*.c; do
    ${CC:-cc} -std=c11 -O1 -g -Wall -Wextra -Werror -fsanitize=address,undefined -fno-sanitize-recover=all \
        -o "$out/${test%.c}" "$test"
    "$out/${test%.c}"
done
for test in test_*.sh; do
    "./$test"
done
