#!/usr/bin/env python3
"""Compare default and sorted-vector last-region membership on actual firmware."""

from __future__ import annotations

import argparse
import json
import math
import re
import statistics
from pathlib import Path


FIELDS = (
    "mips",
    "execMips",
    "nativeInstructionsRetiredMeasured",
    "nativeRunsMeasured",
    "interpreterFallbacksMeasured",
    "nativeAccountingConsistent",
    "executionTimeWindowValid",
    "nativeOptIn",
    "validation",
)


def load_run(path: Path, *, sorted_hint: bool) -> dict[str, object]:
    text = path.read_text(encoding="utf-8", errors="replace")
    values: dict[str, str] = {}
    for line in text.splitlines():
        line = re.sub(r"\x1b\[[0-9;]*m", "", line).replace("\r", "").strip()
        for field in FIELDS:
            if line.startswith(field + "="):
                values[field] = line.split("=", 1)[1].strip()
    missing = [field for field in FIELDS if field not in values]
    if missing:
        raise ValueError(f"{path}: missing fields: {', '.join(missing)}")
    if values["nativeOptIn"].lower() != "true":
        raise ValueError(f"{path}: Native DBT opt-in was not active")
    if values["validation"] != "PASS":
        raise ValueError(f"{path}: validation={values['validation']!r}")
    if values["nativeAccountingConsistent"].lower() != "true":
        raise ValueError(f"{path}: native accounting consistency check failed")
    if values["executionTimeWindowValid"].lower() != "true":
        raise ValueError(f"{path}: execution time window validation failed")
    config = next((line for line in text.splitlines() if "[rv64-dbt-config]" in line), "")
    expected = (
        "sorted-region-hint=1" if sorted_hint else "sorted-region-hint=0"
    )
    if expected not in config:
        raise ValueError(f"{path}: expected {expected!r} in config: {config}")
    if "linear-region-hint=0" not in config or "tiered-jit=0" not in config:
        raise ValueError(f"{path}: unexpected linear-hint or Tier-2 configuration: {config}")

    result: dict[str, object] = {"file": path.name}
    for key in ("mips", "execMips"):
        value = float(values[key])
        if not math.isfinite(value) or value <= 0:
            raise ValueError(f"{path}: invalid {key}={values[key]!r}")
        result[key] = value
    for key in ("nativeInstructionsRetiredMeasured", "nativeRunsMeasured",
                "interpreterFallbacksMeasured"):
        value = int(values[key])
        if value < 0:
            raise ValueError(f"{path}: invalid {key}={values[key]!r}")
        result[key] = value
    if result["nativeRunsMeasured"] == 0:
        raise ValueError(f"{path}: no Native runs were measured")
    result["meanInstructionsPerNativeRun"] = (
        result["nativeInstructionsRetiredMeasured"] / result["nativeRunsMeasured"]
    )
    return result


def median(rows: list[dict[str, object]], field: str) -> float:
    return float(statistics.median(float(row[field]) for row in rows))


def pct(base: float, candidate: float) -> float:
    return (candidate / base - 1.0) * 100.0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--directory", type=Path, default=Path("."))
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--output", type=Path,
                        default=Path("firmware-sorted-region-hint-ab-summary.json"))
    args = parser.parse_args()
    if not 1 <= args.repeats <= 5:
        parser.error("--repeats must be between 1 and 5")

    baseline = [
        load_run(args.directory / f"firmware-native-run-{i}.log", sorted_hint=False)
        for i in range(1, args.repeats + 1)
    ]
    sorted_hint = [
        load_run(args.directory / f"firmware-native-sorted-region-hint-run-{i}.log",
                 sorted_hint=True)
        for i in range(1, args.repeats + 1)
    ]
    base_mips, sorted_mips = median(baseline, "mips"), median(sorted_hint, "mips")
    base_exec, sorted_exec = median(baseline, "execMips"), median(sorted_hint, "execMips")
    mips_delta, exec_delta = pct(base_mips, sorted_mips), pct(base_exec, sorted_exec)
    if mips_delta >= 5.0 and exec_delta >= 5.0:
        decision = "PROMISING_REQUIRES_FURTHER_VALIDATION"
    elif mips_delta <= -5.0 or exec_delta <= -5.0:
        decision = "REGRESSION_KEEP_DEFAULT_HASH_LOOKUP"
    else:
        decision = "NO_CLEAR_GAIN_KEEP_DEFAULT_HASH_LOOKUP"

    summary = {
        "repeats": args.repeats,
        "measurement": "uninstrumented actual-firmware throughput; same baseline runs as Tier-2 A/B",
        "baseline": {
            "runs": baseline,
            "medianMips": base_mips,
            "medianExecMips": base_exec,
            "medianInstructionsPerNativeRun": median(baseline, "meanInstructionsPerNativeRun"),
        },
        "sortedRegionHint": {
            "runs": sorted_hint,
            "medianMips": sorted_mips,
            "medianExecMips": sorted_exec,
            "medianInstructionsPerNativeRun": median(sorted_hint, "meanInstructionsPerNativeRun"),
        },
        "deltaPercent": {"mips": mips_delta, "execMips": exec_delta},
        "decision": decision,
    }
    args.output.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(f"Actual firmware sorted region-hint A/B ({args.repeats} runs; medians)")
    print(f"Default hash:  mips={base_mips:.3f}, execMips={base_exec:.3f}")
    print(f"Sorted vector: mips={sorted_mips:.3f}, execMips={sorted_exec:.3f}")
    print(f"Delta:         mips={mips_delta:+.2f}%, execMips={exec_delta:+.2f}%")
    print(f"Decision:      {decision}")
    print(f"Summary:       {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
