#!/usr/bin/env bash
# Tests the plain-Java core (Bluetooth parsing, workout journal, FIT file) on any computer with Java 8+ and Python 3.
set -euo pipefail
cd "$(dirname "$0")/.."
rm -rf build-test && mkdir -p build-test
SRC=android/src/ca/clk/treadmill
javac -source 8 -target 8 -nowarn -d build-test "$SRC/Ftms.java" "$SRC/Workout.java" "$SRC/FitWriter.java" test/CoreTest.java
java -cp build-test CoreTest build-test/sample.fit
python3 -c "import fitdecode" 2>/dev/null || pip install -q fitdecode
python3 test/check_fit.py build-test/sample.fit
