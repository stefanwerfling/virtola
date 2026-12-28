#!/bin/sh
# Runs all tests that need no phone, as CI does (.github/workflows/ci.yml).
# Needs flutter, dbus-daemon, python3-gi, a C compiler and, for proot,
# curl, unzip and libtalloc. bluetoothctl, Blueman and PulseAudio's Bluetooth
# module are tested with when installed (tests/guest/test_bluetooth_clients.py).
set -e
cd "$(dirname "$0")/.."
echo "== Flutter"
flutter analyze
flutter test
echo "== Android unit tests"
(cd android && ./gradlew -q :app:testDebugUnitTest)
echo "== Guest scripts"
python3 -W error::ResourceWarning -m unittest discover -s tests/guest
echo "== Native helpers"
tests/native/run.sh
echo "== proot (ownership patches)"
tests/proot/run.sh
echo "All tests passed."
