#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SOURCE_DIR="${1:-$ROOT_DIR/run/firmware}"
RESOURCE_DIR="$ROOT_DIR/common/src/main/resources/assets/mineriscraft/firmware"
FLASH_SIZE=$((32 * 1024 * 1024))
MAX_OPENSBI_SIZE=$((16 * 1024 * 1024))

fail() {
    echo "Firmware packaging error: $*" >&2
    exit 1
}

[[ -d "$SOURCE_DIR" ]] || fail "source directory not found: $SOURCE_DIR"
for file in fw_jump.bin RISCV_VIRT_CODE.fd RISCV_VIRT_VARS.fd; do
    [[ -f "$SOURCE_DIR/$file" ]] || fail "missing $SOURCE_DIR/$file"
done

opensbi_size="$(wc -c < "$SOURCE_DIR/fw_jump.bin")"
(( opensbi_size >= 4096 && opensbi_size <= MAX_OPENSBI_SIZE )) \
    || fail "fw_jump.bin must be between 4 KiB and 16 MiB"
for file in RISCV_VIRT_CODE.fd RISCV_VIRT_VARS.fd; do
    size="$(wc -c < "$SOURCE_DIR/$file")"
    (( size == FLASH_SIZE )) || fail "$file must be exactly 32 MiB (got $size)"
done

mkdir -p "$RESOURCE_DIR"
for file in fw_jump.bin RISCV_VIRT_CODE.fd RISCV_VIRT_VARS.fd; do
    gzip -n -9 -c "$SOURCE_DIR/$file" > "$RESOURCE_DIR/$file.gz.tmp"
    mv "$RESOURCE_DIR/$file.gz.tmp" "$RESOURCE_DIR/$file.gz"
done

{
    echo "Embedded RISC-V UEFI firmware resources"
    echo "OpenSBI: $opensbi_size bytes"
    echo "EDK2 CODE: $FLASH_SIZE bytes"
    echo "EDK2 VARS template: $FLASH_SIZE bytes"
    echo "Compression: gzip -9"
} > "$RESOURCE_DIR/EMBEDDED-MANIFEST.txt"

echo "Embedded firmware resources prepared for the common mod JAR:"
ls -lh "$RESOURCE_DIR"
