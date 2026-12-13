#!/usr/bin/env bash
set -euo pipefail

# Run from the MineRISCraft repository root. Each condition gets a fresh JVM,
# while the Latin-square order balances host/JIT/thermal position effects.
GRADLE_CMD="${GRADLE:-./gradlew}"
WORKLOAD="${1:---integer}"
ROUNDS="${ROUNDS:-5}"
WARMUP="${WARMUP:-1000000}"
INSTRUCTIONS="${INSTRUCTIONS:-10000000}"

if [[ ! -x "$GRADLE_CMD" ]] && ! command -v "$GRADLE_CMD" >/dev/null 2>&1; then
  echo "Gradle executable not found: $GRADLE_CMD" >&2
  exit 2
fi

run_native() {
  local native_batch="$1"
  local scheduler_batch="$2"
  echo
  echo "=== round=$round workload=$WORKLOAD NativeBatch=$native_batch SchedulerBatch=$scheduler_batch ==="
  "$GRADLE_CMD" :common:benchmarkVmParityNative \
    -PnativeBatch="$native_batch" \
    -PbenchmarkWorkload="$WORKLOAD" \
    -PbenchmarkWarmup="$WARMUP" \
    -PbenchmarkInstructions="$INSTRUCTIONS" \
    -PbenchmarkBatch="$scheduler_batch" \
    -PbenchmarkSamples=1
}

echo "=== Interpreter baseline: workload=$WORKLOAD ==="
"$GRADLE_CMD" :common:benchmarkVmParity \
  -PbenchmarkPath=--sedna \
  -PbenchmarkWorkload="$WORKLOAD" \
  -PbenchmarkWarmup="$WARMUP" \
  -PbenchmarkInstructions="$INSTRUCTIONS" \
  -PbenchmarkBatch=250000 \
  -PbenchmarkSamples=5

for ((round=0; round<ROUNDS; round++)); do
  case $((round % 4)) in
    0) order=(A B C D) ;;
    1) order=(B D A C) ;;
    2) order=(C A D B) ;;
    3) order=(D C B A) ;;
  esac

  for condition in "${order[@]}"; do
    case "$condition" in
      A) run_native 16384 245760 ;;
      B) run_native 15840 245760 ;;
      C) run_native 16384 253440 ;;
      D) run_native 15840 253440 ;;
    esac
  done
done
