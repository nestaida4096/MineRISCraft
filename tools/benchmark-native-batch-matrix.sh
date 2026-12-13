#!/usr/bin/env bash
set -euo pipefail

# Run from the MineRISCraft repository root. Each condition gets a fresh JVM,
# while the Latin-square order balances host/JIT/thermal position effects.
if [[ -n "${GRADLE:-}" ]]; then
  GRADLE_CMD="$GRADLE"
elif [[ -x ./gradlew ]]; then
  GRADLE_CMD="./gradlew"
elif command -v gradle >/dev/null 2>&1; then
  GRADLE_CMD="$(command -v gradle)"
else
  echo "Gradle executable not found. Set GRADLE to its path, or add gradle to PATH." >&2
  exit 2
fi
WORKLOAD="${1:---integer}"
ROUNDS="${ROUNDS:-5}"
WARMUP="${WARMUP:-1000000}"
INSTRUCTIONS="${INSTRUCTIONS:-10000000}"

case "$WORKLOAD" in
  --integer) BLOCK_SIZE=4 ;;
  --mixed) BLOCK_SIZE=16 ;;
  --region) BLOCK_SIZE=5 ;;
  --memory) BLOCK_SIZE=6 ;;
  --m-mul-paired) BLOCK_SIZE=9 ;;
  --m-mul-separate) BLOCK_SIZE=8 ;;
  *)
    echo "Unsupported workload: $WORKLOAD" >&2
    exit 2
    ;;
esac

round_up_to_block() {
  local value="$1"
  if (( value <= 0 )); then
    echo "Instruction counts must be positive: $value" >&2
    exit 2
  fi
  echo $(( ((value + BLOCK_SIZE - 1) / BLOCK_SIZE) * BLOCK_SIZE ))
}

REQUESTED_WARMUP="$WARMUP"
REQUESTED_INSTRUCTIONS="$INSTRUCTIONS"
WARMUP="$(round_up_to_block "$WARMUP")"
INSTRUCTIONS="$(round_up_to_block "$INSTRUCTIONS")"

if [[ "$WARMUP" != "$REQUESTED_WARMUP" || "$INSTRUCTIONS" != "$REQUESTED_INSTRUCTIONS" ]]; then
  echo "Adjusted instruction counts for $WORKLOAD (block size $BLOCK_SIZE):"
  echo "  warmup: $REQUESTED_WARMUP -> $WARMUP"
  echo "  measured: $REQUESTED_INSTRUCTIONS -> $INSTRUCTIONS"
fi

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
