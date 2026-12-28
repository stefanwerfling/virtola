#!/bin/sh
# Tests native/gpu/virtola-gpu-probe.c on the host, built with the
# sanitizers, against Mesa's software Vulkan (lavapipe): Vulkan works there,
# while dma-buf sharing and sync_file export are missing, so the checks
# must fail one by one, each saying why, without Vulkan itself failing.
# Without any Vulkan driver it must say where it stopped. --ubwc (the
# test of Turnip's UBWC hint) must read back every color it cleared, and
# refuse a wrong duration.
#
# Needs the Vulkan loader, its headers (or native/.sysroot's) and lavapipe;
# skipped without them, unless VIRTOLA_REQUIRE_LAVAPIPE is set (CI).
# Run by tests/native/run.sh.
set -e
cd "$(dirname "$0")"
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT

skip() {
    if [ -n "$VIRTOLA_REQUIRE_LAVAPIPE" ]; then
        echo "gpu probe: $1" >&2
        exit 1
    fi
    echo "gpu probe: skipped ($1)"
    exit 0
}

icd=$(ls /usr/share/vulkan/icd.d/lvp_icd*.json 2>/dev/null | head -1)
[ -n "$icd" ] || skip "no lavapipe (mesa-vulkan-drivers)"
include=
if [ ! -f /usr/include/vulkan/vulkan.h ]; then
    [ -d ../../native/.sysroot/usr/include/vulkan ] || skip "no Vulkan headers (libvulkan-dev)"
    mkdir "$out/include"
    ln -s "$PWD/../../native/.sysroot/usr/include/vulkan" "$out/include/vulkan"
    ln -s "$PWD/../../native/.sysroot/usr/include/vk_video" "$out/include/vk_video"
    include="-isystem $out/include"
fi
# shellcheck disable=SC2086 # $include is one option or none
${CC:-cc} -std=gnu11 -O1 -g -Wall -Wextra -Werror -fsanitize=address,undefined -fno-sanitize-recover=all \
    $include -o "$out/probe" ../../native/gpu/virtola-gpu-probe.c -ldl
# lavapipe leaks a little on its own; that is not the probe's.
export ASAN_OPTIONS=detect_leaks=0

VK_ICD_FILENAMES=$icd "$out/probe" > "$out/lavapipe.json" 2> "$out/lavapipe.err" || {
    cat "$out/lavapipe.json" "$out/lavapipe.err" >&2
    echo "gpu probe: failed on lavapipe" >&2
    exit 1
}
VK_ICD_FILENAMES=$icd "$out/probe" --ubwc 1 > "$out/ubwc.json" 2> "$out/ubwc.err" || {
    cat "$out/ubwc.json" "$out/ubwc.err" >&2
    echo "gpu probe: --ubwc failed on lavapipe" >&2
    exit 1
}
if "$out/probe" --ubwc 0 > /dev/null 2>&1; then
    echo "gpu probe: --ubwc 0 accepted" >&2
    exit 1
fi
status=0
VK_ICD_FILENAMES=/nonexistent.json "$out/probe" > "$out/none.json" 2> "$out/none.err" || status=$?

python3 - "$out/lavapipe.json" "$out/none.json" "$status" "$out/ubwc.json" <<'EOF'
import json, sys

def last_json(path):
    lines = [l for l in open(path).read().splitlines() if l.startswith("{")]
    assert lines, f"{path}: no JSON line"
    return json.loads(lines[-1])

lvp = last_json(sys.argv[1])
assert lvp["ok"] is True, lvp
assert "llvmpipe" in lvp["device"], lvp["device"]
checks = lvp["checks"]
assert set(checks) == {"external_memory", "drm_modifiers", "sync"}, checks
for name, check in checks.items():
    assert isinstance(check["ok"], bool), (name, check)
    if not check["ok"]:
        assert isinstance(check.get("why"), str) and check["why"], (name, "fails without a reason", check)
    else:
        assert "why" not in check, (name, check)
# lavapipe has timeline semaphores, so that part must pass on its own.
assert checks["sync"]["timeline"] is True, checks["sync"]
assert checks["sync"]["ok"] == (checks["sync"]["timeline"] and checks["sync"]["sync_fd"]), checks["sync"]

ubwc = last_json(sys.argv[4])
assert ubwc["ok"] is True and "checks" not in ubwc, ubwc
u = ubwc["ubwc"]
assert u["frames"] > 10 and u["zero_reads"] == 0 and u["wrong_reads"] == 0 and u["failure_times"] == [], u
assert u["hint"] == "default", u

none = last_json(sys.argv[2])
assert none["ok"] is False and none["step"] == "vkCreateInstance", none
assert sys.argv[3] == "1", f"exit {sys.argv[3]} without Vulkan"
print("gpu probe: ok (lavapipe: " +
      ", ".join(f"{n} {'ok' if c['ok'] else 'no: ' + c['why']}" for n, c in checks.items()) +
      f"; --ubwc {u['frames']} frames clean)")
EOF
