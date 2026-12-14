#!/usr/bin/env bash
set -Eeuo pipefail

usage() {
    echo "Usage: $0 <native-release-directory> <output-directory>" >&2
    exit 2
}

[[ $# -eq 2 ]] || usage
release_dir="$(cd "$1" && pwd)"
output_dir="$2"
: "${CONDA_PREFIX:?Activate the llvmdev environment before staging the Linux runtime}"

jni="$release_dir/libmineriscraft_rv64_dbt_jni.so"
c_api="$release_dir/libmineriscraft_rv64_dbt.so"
for file in "$jni" "$c_api"; do
    [[ -f "$file" ]] || { echo "Required Native DBT shared library is missing: $file" >&2; exit 1; }
    readelf -h "$file" | grep -q 'Advanced Micro Devices X86-64' || {
        echo "Expected an x86-64 ELF shared library: $file" >&2
        exit 1
    }
done
command -v lddtree >/dev/null || {
    echo "lddtree is required (Ubuntu: sudo apt-get install pax-utils)." >&2
    exit 1
}
command -v patchelf >/dev/null || {
    echo "patchelf is required (Ubuntu: sudo apt-get install patchelf)." >&2
    exit 1
}

rm -rf "$output_dir"
mkdir -p "$output_dir"
output_dir="$(cd "$output_dir" && pwd)"
export LD_LIBRARY_PATH="$release_dir:$CONDA_PREFIX/lib${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"

# lddtree follows the complete DT_NEEDED closure. Its -l output is a flattened
# pre-order list; reverse it to put transitive dependencies before dependants.
mapfile -t closure < <(lddtree -l "$jni" | awk '/^\// { print }')
(("${#closure[@]}" > 0)) || {
    echo "lddtree did not resolve any ELF dependencies for $jni" >&2
    exit 1
}

jni_real="$(readlink -f "$jni")"
declare -A staged_hashes=()
declare -A staged_sources=()
declare -a ordered_libraries=()

is_system_library() {
    case "$1" in
        /lib/*|/lib64/*|/usr/lib/*|/usr/lib64/*) return 0 ;;
        *) return 1 ;;
    esac
}

stage_library() {
    local source="$1"
    local name
    local destination
    local hash
    name="$(basename "$source")"
    destination="$output_dir/$name"
    [[ -f "$source" ]] || { echo "Resolved ELF dependency does not exist: $source" >&2; exit 1; }

    if [[ -e "$destination" ]]; then
        hash="$(sha256sum "$source" | awk '{print $1}')"
        [[ "${staged_hashes[$name]}" == "$hash" ]] || {
            echo "Conflicting ELF dependencies share the filename $name" >&2
            exit 1
        }
        return
    fi

    # Dereference system/package-manager symlinks while preserving the DT_NEEDED
    # basename. Every staged ELF gets an origin-relative search path so its own
    # transitive LLVM dependencies resolve beside it after JAR extraction.
    cp -L "$source" "$destination"
    patchelf --set-rpath '$ORIGIN' "$destination"
    hash="$(sha256sum "$destination" | awk '{print $1}')"
    staged_hashes[$name]="$hash"
    if [[ "$source" == "$CONDA_PREFIX/"* ]]; then
        staged_sources[$name]="LLVMRuntime"
    elif [[ "$source" == "$release_dir/"* ]]; then
        staged_sources[$name]="NativeRelease"
    else
        staged_sources[$name]="RuntimeDependency"
    fi
    ordered_libraries+=("$name")
    echo "Staged Linux dependency: $name <- $source"
}

# Keep non-system dependencies only. glibc, the ELF interpreter, libstdc++ and
# other distribution libraries remain host dependencies; conda/LLVM libraries
# and the MineRISCraft C ABI are bundled.
for ((index=${#closure[@]}-1; index>=0; index--)); do
    dependency="${closure[index]}"
    dependency_real="$(readlink -f "$dependency")"
    [[ "$dependency_real" != "$jni_real" ]] || continue
    if is_system_library "$dependency_real"; then
        continue
    fi
    stage_library "$dependency"
done

# Ensure the C ABI is present even if the dependency walker emits only canonical
# targets, and put the JNI bridge last as required by NativeRuntimeLoader.
c_api_name="$(basename "$c_api")"
if [[ ! -f "$output_dir/$c_api_name" ]]; then
    stage_library "$c_api"
fi
stage_library "$jni"

library_list="$(IFS=';'; echo "${ordered_libraries[*]}")"
[[ "${ordered_libraries[-1]}" == "libmineriscraft_rv64_dbt_jni.so" ]] || {
    echo "JNI bridge must be the final library in the load order." >&2
    exit 1
}
[[ ";${library_list};" == *";libmineriscraft_rv64_dbt.so;"* ]] || {
    echo "Native DBT C ABI library is missing from the dependency closure." >&2
    exit 1
}

manifest="$output_dir/native-runtime.properties"
{
    echo "status=READY"
    echo "platform=linux-x86_64"
    echo "machine=AMD64"
    printf 'libraries=%s\n' "$(IFS=';'; echo "${ordered_libraries[*]}")"
    for name in "${ordered_libraries[@]}"; do
        echo "sha256.$name=${staged_hashes[$name]}"
        echo "source.$name=${staged_sources[$name]}"
    done
} > "$manifest"

echo "Linux Native DBT runtime staged: ${#ordered_libraries[@]} libraries"
echo "Runtime directory: $output_dir"
