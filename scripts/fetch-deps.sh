#!/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
CACHE_DIR="${DEPS_CACHE_DIR:-$ROOT_DIR/libs/cache}"

mkdir -p "$CACHE_DIR"

MAVEN_BASE="https://dl.google.com/dl/android/maven2"

extract_jar_from_aar() {
    local aar_file="$1"
    local out_jar="$2"
    if command -v unzip >/dev/null 2>&1; then
        unzip -p "$aar_file" classes.jar > "$out_jar"
    else
        python3 - "$aar_file" "$out_jar" <<'PYEOF'
import sys, zipfile
aar_path, jar_path = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(aar_path, 'r') as zf:
    with open(jar_path, 'wb') as out:
        out.write(zf.read('classes.jar'))
PYEOF
    fi
}

fetch_artifact() {
    local rel_url="$1"
    local packaging="$2"
    local out_name="$3"
    local dest="$CACHE_DIR/$out_name"

    if [ -s "$dest" ]; then
        return 0
    fi

    local url="$MAVEN_BASE/$rel_url"
    local tmp_dl="$dest.tmp.dl"
    local tmp_jar="$dest.tmp.jar"
    rm -f "$tmp_dl" "$tmp_jar"

    echo "[fetch-deps] Downloading $out_name from $url ..."
    curl -fsSL --retry 3 --retry-delay 2 --connect-timeout 15 --max-time 60 -o "$tmp_dl" "$url"

    if [ "$packaging" = "aar" ]; then
        extract_jar_from_aar "$tmp_dl" "$tmp_jar"
        rm -f "$tmp_dl"
    else
        mv "$tmp_dl" "$tmp_jar"
    fi

    if [ ! -s "$tmp_jar" ]; then
        echo "[fetch-deps] ERROR: Extracted empty jar for $out_name" >&2
        rm -f "$tmp_jar"
        exit 1
    fi

    mv "$tmp_jar" "$dest"
}

# androidx.webkit:webkit:1.12.1 and its minimal compile/runtime transitive dependencies
fetch_artifact "androidx/webkit/webkit/1.12.1/webkit-1.12.1.aar" "aar" "androidx-webkit-1.12.1.jar"
fetch_artifact "androidx/annotation/annotation-jvm/1.8.1/annotation-jvm-1.8.1.jar" "jar" "androidx-annotation-jvm-1.8.1.jar"
fetch_artifact "androidx/annotation/annotation-experimental/1.4.1/annotation-experimental-1.4.1.aar" "aar" "androidx-annotation-experimental-1.4.1.jar"
fetch_artifact "androidx/core/core/1.1.0/core-1.1.0.aar" "aar" "androidx-core-1.1.0.jar"
fetch_artifact "androidx/collection/collection/1.0.0/collection-1.0.0.jar" "jar" "androidx-collection-1.0.0.jar"
fetch_artifact "androidx/versionedparcelable/versionedparcelable/1.1.0/versionedparcelable-1.1.0.aar" "aar" "androidx-versionedparcelable-1.1.0.jar"
fetch_artifact "androidx/lifecycle/lifecycle-runtime/2.0.0/lifecycle-runtime-2.0.0.aar" "aar" "androidx-lifecycle-runtime-2.0.0.jar"
fetch_artifact "androidx/lifecycle/lifecycle-common/2.0.0/lifecycle-common-2.0.0.jar" "jar" "androidx-lifecycle-common-2.0.0.jar"
fetch_artifact "androidx/arch/core/core-common/2.0.0/core-common-2.0.0.jar" "jar" "androidx-arch-core-common-2.0.0.jar"

echo "[fetch-deps] Dependencies ready in $CACHE_DIR"
