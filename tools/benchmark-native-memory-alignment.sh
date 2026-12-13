#!/usr/bin/env bash
set -euo pipefail

# Focused diagnostic for the RAM Load/Store workload. All tested batch sizes
# share the 6-instruction loop boundary except 16384, which is the control
# condition that previously showed the throughput drop.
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

ROUNDS="${ROUNDS:-6}"
WARMUP="${WARMUP:-1000000}"
INSTRUCTIONS="${INSTRUCTIONS:-10000000}"
SCHEDULER_BATCH="${SCHEDULER_BATCH:-245760}"
BLOCK_SIZE=6
BATCH_15840=15840
BATCH_16380=16380
BATCH_CONTROL=16384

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
if (( SCHEDULER_BATCH <= 0 || SCHEDULER_BATCH % BLOCK_SIZE != 0 )); then
  echo "SCHEDULER_BATCH must be a positive multiple of $BLOCK_SIZE." >&2
  exit 2
fi
if (( ROUNDS < 6 )); then
  echo "ROUNDS must be at least 6 to balance all three run positions." >&2
  exit 2
fi

if [[ ! -x "$GRADLE_CMD" ]] && ! command -v "$GRADLE_CMD" >/dev/null 2>&1; then
  echo "Gradle executable not found: $GRADLE_CMD" >&2
  exit 2
fi

echo "RAM Load/Store NativeBatch alignment diagnostic"
echo "  rounds=$ROUNDS schedulerBatch=$SCHEDULER_BATCH"
echo "  warmup=$REQUESTED_WARMUP -> $WARMUP"
echo "  instructions=$REQUESTED_INSTRUCTIONS -> $INSTRUCTIONS"
echo "  candidates: $BATCH_15840 (6-aligned), $BATCH_16380 (6-aligned), $BATCH_CONTROL (control)"
echo "  region tracing: enabled"

run_native() {
  local native_batch="$1"
  echo
  echo "=== round=$round workload=--memory NativeBatch=$native_batch SchedulerBatch=$SCHEDULER_BATCH ==="
  MINE_RV64_DBT_TRACE_REGIONS=1 "$GRADLE_CMD" --no-daemon :common:benchmarkVmParityNative \
    -PnativeBatch="$native_batch" \
    -PbenchmarkWorkload=--memory \
    -PbenchmarkWarmup="$WARMUP" \
    -PbenchmarkInstructions="$INSTRUCTIONS" \
    -PbenchmarkBatch="$SCHEDULER_BATCH" \
    -PbenchmarkSamples=1
}

# Six balanced permutations: every candidate appears twice in each position.
orders=(ABC BCA CAB ACB CBA BAC)
for ((round=0; round<ROUNDS; round++)); do
  order="${orders[$((round % 6))]}"
  echo
  echo "######## ROUND $((round + 1))/$ROUNDS order=$order ########"
  for ((i=0; i<3; i++)); do
    case "${order:$i:1}" in
      A) run_native "$BATCH_15840" ;;
      B) run_native "$BATCH_16380" ;;
      C) run_native "$BATCH_CONTROL" ;;
    esac
  done
done
