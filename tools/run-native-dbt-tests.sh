#!/usr/bin/env bash
set -Eeuo pipefail

usage() {
  cat <<'USAGE'
Usage:
  bash tools/run-native-dbt-tests.sh [--test-only] [--build-dir DIR] [--config CONFIG] [--regex REGEX]

Default:
  Build all Native DBT targets, then run the registered CTest suite.

--test-only:
  Do not invoke the build system. Run tests using already-built binaries only.
USAGE
}

test_only=0
build_dir="native/build"
configuration="Release"
test_regex=".*"

while (($#)); do
  case "$1" in
    --test-only) test_only=1; shift ;;
    --build-dir)
      (($# >= 2)) || { echo "ERROR: --build-dir requires a value" >&2; exit 2; }
      build_dir="$2"; shift 2 ;;
    --config)
      (($# >= 2)) || { echo "ERROR: --config requires a value" >&2; exit 2; }
      configuration="$2"; shift 2 ;;
    --regex)
      (($# >= 2)) || { echo "ERROR: --regex requires a value" >&2; exit 2; }
      test_regex="$2"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "ERROR: unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

repo_root="$(cd -- "$(dirname -- "$BASH_SOURCE")/.." && pwd)"
if [[ "$build_dir" != /* ]]; then
  build_dir="$repo_root/$build_dir"
fi
if [[ ! -d "$build_dir" ]]; then
  echo "ERROR: native build directory does not exist: $build_dir" >&2
  exit 2
fi
build_dir="$(cd -- "$build_dir" && pwd)"

for required in CMakeCache.txt CTestTestfile.cmake; do
  if [[ ! -f "$build_dir/$required" ]]; then
    echo "ERROR: $required is missing under $build_dir" >&2
    echo "Configure native/ with the project's LLVM and JNI settings first." >&2
    exit 2
  fi
done

command -v cmake >/dev/null 2>&1 || { echo "ERROR: cmake is not on PATH" >&2; exit 2; }
command -v ctest >/dev/null 2>&1 || { echo "ERROR: ctest is not on PATH" >&2; exit 2; }

log="$build_dir/native-tests-$(date +%Y%m%d-%H%M%S).log"
mode="build-and-test"
((test_only)) && mode="test-only"
{
  echo "MODE=$mode"
  echo "BUILD_DIRECTORY=$build_dir"
  echo "CONFIGURATION=$configuration"
  echo "TEST_REGEX=$test_regex"
  cmake --version
  ctest --version
} | tee "$log"

run_logged() {
  local label="$1"
  shift
  echo "===== $label =====" | tee -a "$log"
  set +e
  "$@" 2>&1 | tee -a "$log"
  local code=${PIPESTATUS[0]}
  set -e
  echo "${label}_EXIT=$code" | tee -a "$log"
  return "$code"
}

if ((!test_only)); then
  if run_logged BUILD_ALL_TARGETS cmake --build "$build_dir" --config "$configuration" --parallel; then
    :
  else
    code=$?
    echo "BUILD FAILED. No clean/reset/cache deletion was performed." | tee -a "$log"
    echo "LOG=$log"
    exit "$code"
  fi
else
  echo "TEST-ONLY: cmake --build will not be called." | tee -a "$log"
fi

set +e
list_output="$(ctest --test-dir "$build_dir" -C "$configuration" -N -R "$test_regex" 2>&1)"
list_code=$?
set -e
printf '%s\n' "$list_output" | tee -a "$log"
if ((list_code != 0)) || grep -q "Could not find executable" <<<"$list_output" ||
   grep -Eqi "Total Tests:[[:space:]]*0|No tests were found" <<<"$list_output"; then
  echo "TEST_INVENTORY_EXIT=$list_code" | tee -a "$log"
  echo "TEST INVENTORY FAILED: missing test binaries, stale CMake files, or an empty regex." | tee -a "$log"
  echo "For test-only mode, build the targets once without --test-only." | tee -a "$log"
  echo "LOG=$log"
  exit 2
fi

if run_logged RUN_CTEST ctest --test-dir "$build_dir" -C "$configuration" \
    --output-on-failure --verbose -R "$test_regex"; then
  :
else
  code=$?
  if [[ -f "$build_dir/Testing/Temporary/LastTest.log" ]]; then
    echo "===== LAST TEST LOG (TAIL 160) =====" | tee -a "$log"
    tail -n 160 "$build_dir/Testing/Temporary/LastTest.log" | tee -a "$log"
  fi
  echo "TESTS FAILED. LOG=$log"
  exit "$code"
fi

echo "NATIVE DBT TESTS: PASS"
echo "MODE=$mode"
echo "LOG=$log"
