#!/bin/bash
set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

if [ -z "${ANDROID_SDK_ROOT:-}" ]; then
    if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME" ]; then
        ANDROID_SDK_ROOT="$ANDROID_HOME"
    elif [ -d "/usr/local/lib/android/sdk" ]; then
        ANDROID_SDK_ROOT="/usr/local/lib/android/sdk"
    else
        ANDROID_SDK_ROOT="/usr/lib/android-sdk"
    fi
fi

if [ -z "${ANDROID_JAR:-}" ] || [ ! -f "$ANDROID_JAR" ]; then
    if [ -f "$ANDROID_SDK_ROOT/platforms/android-23/android.jar" ]; then
        ANDROID_JAR="$ANDROID_SDK_ROOT/platforms/android-23/android.jar"
    elif [ -f "$ANDROID_SDK_ROOT/platforms/android-28/android.jar" ]; then
        ANDROID_JAR="$ANDROID_SDK_ROOT/platforms/android-28/android.jar"
    else
        ANDROID_JAR="$(ls -1v "$ANDROID_SDK_ROOT"/platforms/android-*/android.jar 2>/dev/null | tail -n 1 || true)"
    fi
fi

if [ ! -d "build/classes" ] || [ "${FROM_BUILD_SH:-0}" != "1" ]; then
    mkdir -p build/gen/com/acid/browser build/classes
    if [ ! -f "build/gen/com/acid/browser/BuildInfo.java" ]; then
        SKIP_TESTS=1 ./build.sh >/dev/null
    else
        javac -proc:none -encoding UTF-8 -source 1.8 -target 1.8 -Xlint:-options \
            -cp "$ANDROID_JAR" \
            $(find src build/gen -name "*.java") \
            -d build/classes
    fi
fi

rm -rf build/test-stubs build/test-classes
mkdir -p build/test-stubs build/test-classes

javac -proc:none -encoding UTF-8 -source 1.8 -target 1.8 -Xlint:-options \
    -cp "$ANDROID_JAR" \
    $(find test/stubs -name "*.java") \
    -d build/test-stubs

javac -proc:none -encoding UTF-8 -source 1.8 -target 1.8 -Xlint:-options \
    -cp "build/test-stubs:build/classes:$ANDROID_JAR" \
    $(find test/com -name "*.java") \
    -d build/test-classes

echo "[VeilTests] Running JVM regression test suite..."
java -cp "build/test-stubs:build/classes:build/test-classes:$ANDROID_JAR" \
    com.acid.browser.TestRunner

echo "[VeilTests] Running JS bridge fill readback regression tests..."
node test/test_fill_readback.js

echo "[VeilTests] Running Batch-1 JS bridge & runtime shim regression tests..."
node test/test_bridge_batch1.js
