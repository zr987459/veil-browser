#!/bin/bash
set -euo pipefail

if [ "${SKIP_MIHOMO:-0}" = "1" ]; then
    echo "[fetch-mihomo] SKIP_MIHOMO=1; skipping Mihomo download."
    exit 0
fi

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
OUT_DIR="${MIHOMO_OUT_DIR:-$ROOT_DIR/native-libs/arm64-v8a}"
OUT_BIN="$OUT_DIR/libmihomo.so"

MIHOMO_TAG="${MIHOMO_TAG:-v1.19.34}"
MIHOMO_ASSET="mihomo-android-arm64-v8-${MIHOMO_TAG}.gz"
MIHOMO_URL="https://github.com/MetaCubeX/mihomo/releases/download/${MIHOMO_TAG}/${MIHOMO_ASSET}"

verify_elf_magic() {
    local file="$1"
    if [ ! -s "$file" ]; then
        return 1
    fi
    local magic_hex
    magic_hex="$(dd if="$file" bs=4 count=1 2>/dev/null | od -An -tx1 | tr -d ' \n')"
    [ "$magic_hex" = "7f454c46" ]
}

if verify_elf_magic "$OUT_BIN"; then
    chmod +x "$OUT_BIN"
    echo "[fetch-mihomo] Cached Mihomo ELF ready: $OUT_BIN"
    exit 0
fi

mkdir -p "$OUT_DIR"
TMP_GZ="$OUT_BIN.tmp.gz"
TMP_SO="$OUT_BIN.tmp.so"
rm -f "$TMP_GZ" "$TMP_SO"

echo "[fetch-mihomo] Downloading $MIHOMO_ASSET from $MIHOMO_URL ..."
curl -fsSL --retry 3 --retry-delay 2 --connect-timeout 15 --max-time 180 -o "$TMP_GZ" "$MIHOMO_URL"

echo "[fetch-mihomo] Decompressing $MIHOMO_ASSET ..."
gzip -dc "$TMP_GZ" > "$TMP_SO"
rm -f "$TMP_GZ"

if ! verify_elf_magic "$TMP_SO"; then
    echo "[fetch-mihomo] ERROR: Downloaded binary failed ELF magic check (\\x7fELF)" >&2
    rm -f "$TMP_SO"
    exit 1
fi

chmod +x "$TMP_SO"
mv "$TMP_SO" "$OUT_BIN"

echo "[fetch-mihomo] Ready: $OUT_BIN ($(wc -c < "$OUT_BIN") bytes)"
