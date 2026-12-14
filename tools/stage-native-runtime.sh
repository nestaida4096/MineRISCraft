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

# Fail closed if any DT_NEEDED edge cannot be resolved. lddtree -l alone omits
# unresolved names, which would otherwise produce an incomplete manifest and
# a runtime failure only after the final JAR was distributed.
dependency_tree="$(lddtree "$jni")"
if grep -Eq '=>[[:space:]]+None|not found' <<< "$dependency_tree"; then
    echo "Unresolved ELF dependency in JNI runtime closure:" >&2
    printf '%s\n' "$dependency_tree" >&2
    exit 1
fi
dependency_list="$(lddtree -l "$jni")"
mapfile -t closure < <(printf '%s\n' "$dependency_list" | awk '/^\// { print }')
(("${#closure[@]}" > 0)) || {
    echo "lddtree did not resolve any ELF dependencies for $jni" >&2
    exit 1
}

jni_real="$(readlink -f "$jni")"
declare -A staged_hashes=()
declare -A staged_input_hashes=()
declare -A staged_sources=()
declare -a ordered_libraries=()

is_system_library() {
    case "$1" in
        /lib/*|/lib64/*|/usr/lib/*|/usr/lib64/*) return 0 ;;
        *) return 1 ;;
    esac
}

library_soname() {
    local source="$1"
    local name
    name="$(patchelf --print-soname "$source" 2>/dev/null || true)"
    if [[ -z "$name" ]]; then
        name="$(basename "$source")"
    fi
    [[ "$name" != */* && "$name" != *\\* && "$name" != "." && "$name" != ".." ]] || {
        echo "Invalid ELF SONAME '$name' in $source" >&2
        exit 1
    }
    printf '%s\n' "$name"
}

stage_library() {
    local source="$1"
    local expected_name="${2:-}"
    local name
    local destination
    local input_hash
    local hash
    name="$(library_soname "$source")"
    if [[ -n "$expected_name" && "$name" != "$expected_name" ]]; then
        echo "Unexpected SONAME for $source: expected '$expected_name', got '$name'" >&2
        exit 1
    fi
    destination="$output_dir/$name"
    [[ -f "$source" ]] || { echo "Resolved ELF dependency does not exist: $source" >&2; exit 1; }
    input_hash="$(sha256sum "$source" | awk '{print $1}')"

    if [[ -e "$destination" ]]; then
        [[ "${staged_input_hashes[$name]}" == "$input_hash" ]] || {
            echo "Conflicting ELF dependencies share the SONAME '$name'" >&2
            exit 1
        }
        return
    fi

    cp -L "$source" "$destination"
    patchelf --set-rpath '$ORIGIN' "$destination"
    hash="$(sha256sum "$destination" | awk '{print $1}')"
    staged_hashes[$name]="$hash"
    staged_input_hashes[$name]="$input_hash"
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

for ((index=${#closure[@]}-1; index>=0; index--)); do
    dependency="${closure[index]}"
    dependency_real="$(readlink -f "$dependency")"
    [[ "$dependency_real" != "$jni_real" ]] || continue
    if is_system_library "$dependency_real"; then
        continue
    fi
    stage_library "$dependency"
done

stage_library "$c_api" "libmineriscraft_rv64_dbt.so"
stage_library "$jni" "libmineriscraft_rv64_dbt_jni.so"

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
