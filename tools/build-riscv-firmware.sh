#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="${WORK_DIR:-$ROOT_DIR/.firmware-build}"
OUTPUT_DIR="${OUTPUT_DIR:-$ROOT_DIR/run/firmware}"
CROSS_COMPILE="${CROSS_COMPILE:-riscv64-linux-gnu-}"
OPEN_SBI_REF="${OPEN_SBI_REF:-d0139edf3168bb63df9b2a499e9031a1a8edd65e}"
EDK2_REF="${EDK2_REF:-e01949cf6947bec095ccd9816e23768be06e984a}"
EDK2_BUILD_TARGET="${EDK2_BUILD_TARGET:-DEBUG}"
EDK2_DEBUG_PRINT_ERROR_LEVEL="${EDK2_DEBUG_PRINT_ERROR_LEVEL:-0x8000154E}"
JOBS="${JOBS:-$(getconf _NPROCESSORS_ONLN 2>/dev/null || echo 2)}"
FLASH_SIZE=$((32 * 1024 * 1024))

require_command() {
    command -v "$1" >/dev/null 2>&1 || {
        echo "Missing required command: $1" >&2
        exit 1
    }
}

clone_or_checkout() {
    local url="$1"
    local directory="$2"
    local ref="$3"

    if [[ ! -d "$directory/.git" ]]; then
        git clone --recurse-submodules "$url" "$directory"
    else
        git -C "$directory" fetch --all --tags
        git -C "$directory" submodule update --init --recursive
    fi
    git -C "$directory" checkout "$ref"
    git -C "$directory" submodule update --init --recursive
}

require_command git
require_command make
require_command python3
require_command "${CROSS_COMPILE}gcc"
export PYTHON_COMMAND="${PYTHON_COMMAND:-$(command -v python3)}"

mkdir -p "$WORK_DIR" "$OUTPUT_DIR"

OPEN_SBI_DIR="$WORK_DIR/opensbi"
EDK2_DIR="$WORK_DIR/edk2"

clone_or_checkout "https://github.com/riscv-software-src/opensbi.git" "$OPEN_SBI_DIR" "$OPEN_SBI_REF"
clone_or_checkout "https://github.com/tianocore/edk2.git" "$EDK2_DIR" "$EDK2_REF"

echo "[1/4] Building OpenSBI fw_jump for the EDK2 pflash entry at 0x20000000"
make -C "$OPEN_SBI_DIR" clean
make -C "$OPEN_SBI_DIR" -j"$JOBS" \
    CROSS_COMPILE="$CROSS_COMPILE" \
    PLATFORM=generic \
    FW_JUMP_ADDR=0x20000000

OPENSBI_IMAGE="$OPEN_SBI_DIR/build/platform/generic/firmware/fw_jump.bin"
if [[ ! -s "$OPENSBI_IMAGE" ]]; then
    echo "OpenSBI fw_jump.bin was not produced." >&2
    exit 1
fi

echo "[2/4] Building EDK2 RISC-V virt UEFI payload ($EDK2_BUILD_TARGET, serial BDS diagnostics)"
if [[ "$EDK2_BUILD_TARGET" != "DEBUG" && "$EDK2_BUILD_TARGET" != "RELEASE" ]]; then
    echo "EDK2_BUILD_TARGET must be DEBUG or RELEASE." >&2
    exit 1
fi
if [[ "$EDK2_BUILD_TARGET" == "DEBUG" ]]; then
    EDK2_BDS_DIAGNOSTICS="enabled"
else
    EDK2_BDS_DIAGNOSTICS="compiled-out (RELEASE target)"
    echo "Warning: RELEASE disables DEBUG() output; use EDK2_BUILD_TARGET=DEBUG for BDS diagnostics." >&2
fi
python3 "$ROOT_DIR/tools/patch-edk2-bds-diagnostics.py" "$EDK2_DIR"
python3 "$ROOT_DIR/tools/patch-edk2-mineriscraft-uefi.py" "$EDK2_DIR"
export WORKSPACE="$EDK2_DIR"
export GCC_RISCV64_PREFIX="$CROSS_COMPILE"
export PACKAGES_PATH="$EDK2_DIR"
export EDK_TOOLS_PATH="$EDK2_DIR/BaseTools"
export CONF_PATH="$EDK2_DIR/Conf"

# EDK2's BuildEnv predates Bash nounset-safe sourcing and reads optional
# variables such as CONF_PATH directly. Keep strict mode for this script,
# but disable nounset only while importing EDK2's environment.
# shellcheck disable=SC1091
set +u
source "$EDK2_DIR/edksetup.sh" --reconfig
set -u

make -C "$EDK2_DIR/BaseTools" -j"$JOBS"
# edksetup.sh has already exported WORKSPACE, CONF_PATH, EDK_TOOLS_PATH,
# and the BaseTools wrappers into PATH. Sourcing it a second time is
# unnecessary and can re-enter BuildEnv with RECONFIG unset.

(
    cd "$EDK2_DIR"
    build -a RISCV64 --buildtarget "$EDK2_BUILD_TARGET" \
        -p OvmfPkg/RiscVVirt/RiscVVirtQemu.dsc -t GCC \
        -D DEBUG_ON_SERIAL_PORT=TRUE \
        -D DEBUG_PRINT_ERROR_LEVEL="$EDK2_DEBUG_PRINT_ERROR_LEVEL"
)

CODE_IMAGE="$(find "$EDK2_DIR/Build" -type f -path "*/${EDK2_BUILD_TARGET}_GCC/FV/RISCV_VIRT_CODE.fd" -print -quit)"
VARS_IMAGE="$(find "$EDK2_DIR/Build" -type f -path "*/${EDK2_BUILD_TARGET}_GCC/FV/RISCV_VIRT_VARS.fd" -print -quit)"
if [[ -z "$CODE_IMAGE" || -z "$VARS_IMAGE" ]]; then
    echo "EDK2 RISC-V virt code/variables images were not produced." >&2
    exit 1
fi

for image in "$CODE_IMAGE" "$VARS_IMAGE"; do
    size="$(wc -c < "$image")"
    if (( size > FLASH_SIZE )); then
        echo "EDK2 image is larger than the 32 MiB RISC-V virt flash window: $image" >&2
        exit 1
    fi
done

echo "[3/4] Staging firmware images in $OUTPUT_DIR"
install -m 0644 "$OPENSBI_IMAGE" "$OUTPUT_DIR/fw_jump.bin"
install -m 0644 "$CODE_IMAGE" "$OUTPUT_DIR/RISCV_VIRT_CODE.fd"
install -m 0644 "$VARS_IMAGE" "$OUTPUT_DIR/RISCV_VIRT_VARS.fd"
truncate -s "$FLASH_SIZE" "$OUTPUT_DIR/RISCV_VIRT_CODE.fd"
truncate -s "$FLASH_SIZE" "$OUTPUT_DIR/RISCV_VIRT_VARS.fd"

{
    echo "OpenSBI ref: $OPEN_SBI_REF"
    echo "OpenSBI commit: $(git -C "$OPEN_SBI_DIR" rev-parse HEAD)"
    echo "EDK2 ref: $EDK2_REF"
    echo "EDK2 build target: $EDK2_BUILD_TARGET"
    echo "EDK2 serial debug mask: $EDK2_DEBUG_PRINT_ERROR_LEVEL"
    echo "EDK2 BDS diagnostics: $EDK2_BDS_DIAGNOSTICS"
    echo "EDK2 commit: $(git -C "$EDK2_DIR" rev-parse HEAD)"
    echo "OpenSBI jump address: 0x20000000"
    echo "EDK2 code/vars flash size: 32 MiB each"
    echo "MineRISCraft GOP: 640x480 at 0x30000000"
    echo "MineRISCraft absolute pointer: 0x10004000"
    echo "MineRISCraft setup app: enabled (en-US, ja-JP)"
    echo "UEFI NVRAM persistence: named VM profiles"
} > "$OUTPUT_DIR/BUILD-MANIFEST.txt"

echo "Firmware bundle created:"
ls -lh "$OUTPUT_DIR"

echo "[4/4] Packaging compressed firmware into the mod resources"
bash "$ROOT_DIR/tools/package-riscv-firmware-resources.sh" "$OUTPUT_DIR"

SEDNA_VERSION="$(sed -n 's/^sedna_version=//p' "$ROOT_DIR/gradle.properties")"
if [[ -z "$SEDNA_VERSION" ]]; then
    echo "Could not determine the pinned Sedna version from gradle.properties." >&2
    exit 1
fi
python3 "$ROOT_DIR/tools/generate-third-party-metadata.py" \
    --opensbi-dir "$OPEN_SBI_DIR" \
    --edk2-dir "$EDK2_DIR" \
    --sedna-version "$SEDNA_VERSION" \
    --output-resource-root "$ROOT_DIR/common/src/main/resources"
