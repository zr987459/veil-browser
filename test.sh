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
    if [ -f "$ANDROID_SDK_ROOT/platforms/android-34/android.jar" ]; then
        ANDROID_JAR="$ANDROID_SDK_ROOT/platforms/android-34/android.jar"
    elif [ -f "$ANDROID_SDK_ROOT/platforms/android-35/android.jar" ]; then
        ANDROID_JAR="$ANDROID_SDK_ROOT/platforms/android-35/android.jar"
    elif [ -f "$ANDROID_SDK_ROOT/platforms/android-28/android.jar" ]; then
        ANDROID_JAR="$ANDROID_SDK_ROOT/platforms/android-28/android.jar"
    else
        ANDROID_JAR="$(ls -1v "$ANDROID_SDK_ROOT"/platforms/android-*/android.jar 2>/dev/null | tail -n 1 || true)"
    fi
fi

DEPS_CACHE_DIR="${DEPS_CACHE_DIR:-$SCRIPT_DIR/libs/cache}"
if [ "${SKIP_FETCH_DEPS:-0}" != "1" ] && [ -x "$SCRIPT_DIR/scripts/fetch-deps.sh" ]; then
    DEPS_CACHE_DIR="$DEPS_CACHE_DIR" "$SCRIPT_DIR/scripts/fetch-deps.sh" >/dev/null
fi
DEP_CLASSPATH=""
if [ -d "$DEPS_CACHE_DIR" ]; then
    for jar_file in "$DEPS_CACHE_DIR"/*.jar; do
        [ -f "$jar_file" ] || continue
        if [ -z "$DEP_CLASSPATH" ]; then
            DEP_CLASSPATH="$jar_file"
        else
            DEP_CLASSPATH="$DEP_CLASSPATH:$jar_file"
        fi
    done
fi
COMPILE_CP="$ANDROID_JAR${DEP_CLASSPATH:+:$DEP_CLASSPATH}"

if [ ! -d "build/classes" ] || [ "${FROM_BUILD_SH:-0}" != "1" ]; then
    mkdir -p build/gen/com/acid/browser build/classes
    if [ ! -f "build/gen/com/acid/browser/BuildInfo.java" ]; then
        SKIP_TESTS=1 ./build.sh >/dev/null
    else
        javac -proc:none -encoding UTF-8 -source 1.8 -target 1.8 -Xlint:-options \
            -cp "$COMPILE_CP" \
            $(find src build/gen -name "*.java") \
            -d build/classes
    fi
fi

rm -rf build/test-stubs build/test-classes
mkdir -p build/test-stubs build/test-classes

javac -proc:none -encoding UTF-8 -source 1.8 -target 1.8 -Xlint:-options \
    -cp "$COMPILE_CP" \
    $(find test/stubs -name "*.java") \
    -d build/test-stubs

javac -proc:none -encoding UTF-8 -source 1.8 -target 1.8 -Xlint:-options \
    -cp "build/test-stubs:build/classes:$COMPILE_CP" \
    $(find test/com -name "*.java") \
    -d build/test-classes

echo "[VeilTests] Running JVM regression test suite..."
java -cp "build/test-stubs:build/classes:build/test-classes:$COMPILE_CP" \
    com.acid.browser.TestRunner

echo "[VeilTests] Running JS bridge fill readback regression tests..."
node test/test_fill_readback.js

echo "[VeilTests] Running Batch-1 JS bridge & runtime shim regression tests..."
node test/test_bridge_batch1.js

echo "[VeilTests] Running Phase 2 Anti-Detect JS syntax & VM behavioral tests..."
node --check test/test_veil_antidetect.js
node test/test_veil_antidetect.js
