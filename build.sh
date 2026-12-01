#!/bin/bash
set -e

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

# Resolve Android SDK root (supports Debian /usr/lib/android-sdk and GitHub runner /usr/local/lib/android/sdk)
if [ -z "${ANDROID_SDK_ROOT:-}" ]; then
    if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME" ]; then
        ANDROID_SDK_ROOT="$ANDROID_HOME"
    elif [ -d "/usr/local/lib/android/sdk" ]; then
        ANDROID_SDK_ROOT="/usr/local/lib/android/sdk"
    else
        ANDROID_SDK_ROOT="/usr/lib/android-sdk"
    fi
fi
export ANDROID_SDK_ROOT

# Resolve android.jar (prefer android-34 compileSdk, then android-35/36/28, then latest installed platform)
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
if [ -z "${ANDROID_JAR:-}" ] || [ ! -f "$ANDROID_JAR" ]; then
    echo "[Veil-browser] ERROR: android.jar not found under $ANDROID_SDK_ROOT/platforms/" >&2
    exit 1
fi
export ANDROID_JAR

# Ensure cached AndroidX WebKit dependencies are available
DEPS_CACHE_DIR="${DEPS_CACHE_DIR:-$SCRIPT_DIR/libs/cache}"
if [ "${SKIP_FETCH_DEPS:-0}" != "1" ] && [ -x "$SCRIPT_DIR/scripts/fetch-deps.sh" ]; then
    DEPS_CACHE_DIR="$DEPS_CACHE_DIR" "$SCRIPT_DIR/scripts/fetch-deps.sh"
fi
DEP_JARS=""
DEP_CLASSPATH=""
if [ -d "$DEPS_CACHE_DIR" ]; then
    for jar_file in "$DEPS_CACHE_DIR"/*.jar; do
        [ -f "$jar_file" ] || continue
        DEP_JARS="$DEP_JARS $jar_file"
        if [ -z "$DEP_CLASSPATH" ]; then
            DEP_CLASSPATH="$jar_file"
        else
            DEP_CLASSPATH="$DEP_CLASSPATH:$jar_file"
        fi
    done
fi
COMPILE_CP="$ANDROID_JAR${DEP_CLASSPATH:+:$DEP_CLASSPATH}"

find_build_tool() {
    local name="$1"
    local found
    found="$(command -v "$name" 2>/dev/null || true)"
    if [ -n "$found" ] && [ -x "$found" ]; then
        echo "$found"
        return 0
    fi
    found="$(ls -1v "$ANDROID_SDK_ROOT"/build-tools/*/"$name" 2>/dev/null | tail -n 1 || true)"
    if [ -n "$found" ] && [ -x "$found" ]; then
        echo "$found"
        return 0
    fi
    return 1
}

AAPT="${AAPT:-$(find_build_tool aapt || echo /usr/bin/aapt)}"
ZIPALIGN="${ZIPALIGN:-$(find_build_tool zipalign || echo /usr/bin/zipalign)}"
APKSIGNER="${APKSIGNER:-$(find_build_tool apksigner || echo /usr/bin/apksigner)}"

# Prefer dx if explicitly set or available; otherwise fallback to d8 from modern Android build-tools
if [ -z "${DX:-}" ] || [ ! -x "$DX" ]; then
    if [ -x "$ANDROID_SDK_ROOT/build-tools/debian/dx" ]; then
        DX="$ANDROID_SDK_ROOT/build-tools/debian/dx"
    else
        DX="$(find_build_tool dx || true)"
    fi
fi
D8="${D8:-$(find_build_tool d8 || true)}"

APP_PACKAGE="${APP_PACKAGE:-com.ziro.veil}"
APK_OUT="${APK_OUT:-build/Veil-browser.apk}"

KEYSTORE_FILE="${KEYSTORE_FILE:-/root/debug.keystore}"
KEYSTORE_PASS="${KEYSTORE_PASSWORD:-${KEYSTORE_PASS:-android}}"
KEY_ALIAS="${KEY_ALIAS:-androiddebugkey}"
KEY_PASS="${KEY_PASSWORD:-${KEY_PASS:-android}}"

# Extract single-source-of-truth version metadata from AndroidManifest.xml
VERSION_CODE=$(sed -n 's/.*android:versionCode="\([0-9][0-9]*\)".*/\1/p' AndroidManifest.xml | head -1)
VERSION_NAME=$(sed -n 's/.*android:versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml | head -1)
VERSION_CODE="${VERSION_CODE:-1}"
VERSION_NAME="${VERSION_NAME:-0.0.0}"

rm -rf build
mkdir -p build/gen/com/acid/browser build/classes build/apk

cat > build/gen/com/acid/browser/BuildInfo.java <<EOF
package com.acid.browser;

/** Auto-generated from AndroidManifest.xml by build.sh. Do not edit by hand. */
public final class BuildInfo {
    public static final String APPLICATION_ID = "${APP_PACKAGE}";
    public static final int VERSION_CODE = ${VERSION_CODE};
    public static final String VERSION_NAME = "${VERSION_NAME}";
    private BuildInfo() {}
}
EOF

echo "[Veil-browser] SDK: $ANDROID_SDK_ROOT | Platform: $(basename "$(dirname "$ANDROID_JAR")") | Package: $APP_PACKAGE"
echo "[Veil-browser] 1. Generating R.java and initial package with aapt (v${VERSION_NAME} / ${VERSION_CODE})..."
"$AAPT" package -f -m -0 arsc \
    -S res \
    -J build/gen \
    -M AndroidManifest.xml \
    -I "$ANDROID_JAR" \
    --rename-manifest-package "$APP_PACKAGE" \
    -F build/apk/unaligned.apk

echo "[Veil-browser] 2. Compiling Java sources..."
javac -proc:none -encoding UTF-8 -source 1.8 -target 1.8 -Xlint:-options \
    -cp "$COMPILE_CP" \
    $(find src build/gen -name "*.java") \
    -d build/classes

if [ "${SKIP_TESTS:-0}" != "1" ] && [ -x "./test.sh" ]; then
    FROM_BUILD_SH=1 ./test.sh
fi

echo "[Veil-browser] 3. Converting classes to classes.dex (minSdk=24)..."
cd build/classes
if [ -n "${D8:-}" ] && [ -x "$D8" ]; then
    "$D8" --min-api 24 --lib "$ANDROID_JAR" --output .. $(find . -name "*.class") $DEP_JARS
elif [ -n "${DX:-}" ] && [ -x "$DX" ]; then
    "$DX" --dex --min-sdk-version=24 --output=../classes.dex $(find . -name "*.class") $DEP_JARS
else
    echo "[Veil-browser] ERROR: Neither d8 nor dx found under $ANDROID_SDK_ROOT/build-tools/" >&2
    exit 1
fi
cd "$SCRIPT_DIR"

echo "[Veil-browser] 4. Adding classes.dex and assets to APK..."
cd build
"$AAPT" add "apk/unaligned.apk" "classes.dex"
cd "$SCRIPT_DIR"
for a in $(find assets -type f); do
    "$AAPT" add "build/apk/unaligned.apk" "$a"
done

MIHOMO_SO="${MIHOMO_SO:-$SCRIPT_DIR/native-libs/arm64-v8a/libmihomo.so}"
if [ "${SKIP_MIHOMO:-0}" != "1" ] && [ ! -f "$MIHOMO_SO" ] && [ -x "$SCRIPT_DIR/scripts/fetch-mihomo.sh" ]; then
    "$SCRIPT_DIR/scripts/fetch-mihomo.sh"
fi
if [ -f "$MIHOMO_SO" ]; then
    echo "[Veil-browser] 4b. Packaging Mihomo ARM64 native core (lib/arm64-v8a/libmihomo.so)..."
    mkdir -p build/native/lib/arm64-v8a
    cp "$MIHOMO_SO" build/native/lib/arm64-v8a/libmihomo.so
    cd build/native
    "$AAPT" add "$SCRIPT_DIR/build/apk/unaligned.apk" "lib/arm64-v8a/libmihomo.so"
    cd "$SCRIPT_DIR"
fi

echo "[Veil-browser] 5. Zipaligning APK to 4-byte boundary..."
"$ZIPALIGN" -p -f 4 "build/apk/unaligned.apk" "build/apk/aligned.apk"

echo "[Veil-browser] 6. Signing APK..."
if [ ! -f "$KEYSTORE_FILE" ]; then
    echo "[Veil-browser] Keystore not found at $KEYSTORE_FILE; generating ephemeral debug keystore..."
    keytool -genkey -v -keystore "$KEYSTORE_FILE" \
        -storepass "$KEYSTORE_PASS" -alias "$KEY_ALIAS" -keypass "$KEY_PASS" \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi

"$APKSIGNER" sign --ks "$KEYSTORE_FILE" \
    --ks-pass "pass:$KEYSTORE_PASS" \
    --ks-key-alias "$KEY_ALIAS" \
    --key-pass "pass:$KEY_PASS" \
    --out "$APK_OUT" \
    "build/apk/aligned.apk"

if [ -f "$MIHOMO_SO" ]; then
    if ! unzip -l "$APK_OUT" | grep -q "lib/arm64-v8a/libmihomo.so"; then
        echo "[Veil-browser] ERROR: lib/arm64-v8a/libmihomo.so missing from signed APK $APK_OUT" >&2
        exit 1
    fi
fi

echo "[Veil-browser] Build successful: $APK_OUT"
ls -lh "$APK_OUT"
