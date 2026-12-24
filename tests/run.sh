#!/bin/sh
# Runs all tests that need no phone, as CI does (.github/workflows/ci.yml).
# Needs flutter, dbus-daemon, python3-gi and a C compiler.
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
echo "All tests passed."
