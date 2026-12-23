#!/usr/bin/env python3
"""Summarize uninstrumented firmware Native DBT vs background Tier-2 A/B runs."""

from __future__ import annotations

import argparse
import json
import math
import re
import statistics
from pathlib import Path


METRICS = (
    "mips",
    "execMips",
    "nativeInstructionsRetiredMeasured",
    "nativeRunsMeasured",
    "interpreterFallbacksMeasured",
    "nativeOptIn",
    "validation",
)


def read_run(path: Path, *, tiered: bool) -> dict[str, object]:
    text = path.read_text(encoding="utf-8", errors="replace")
    values: dict[str, str] = {}
    for line in text.splitlines():
        line = re.sub(r"\x1b\[[0-9;]*m", "", line).strip()
        for key in METRICS:
            if line.startswith(key + "="):
                values[key] = line.split("=", 1)[1].strip()

    missing = [key for key in METRICS if key not in values]
    if missing:
        raise ValueError(f"{path}: missing benchmark fields: {', '.join(missing)}")
    if values["nativeOptIn"].lower() != "true":
        raise ValueError(f"{path}: Native DBT opt-in was not active")
    if values["validation"] != "PASS":
        raise ValueError(f"{path}: benchmark validation was {values['validation']!r}")

    if tiered:
        if not re.search(r"tiered-jit=1", text):
            raise ValueError(f"{path}: tiered-jit=1 was not reported")
        if not re.search(r"\[rv64-dbt-tiered\]\s+compile-complete.*tier=2 current=1", text):
            raise ValueError(f"{path}: no completed current Tier-2 compilation")
        if "[rv64-dbt-tiered] publish tier=2" not in text:
            raise ValueError(f"{path}: no Tier-2 code publication was recorded")
    elif not re.search(r"tiered-jit=0", text):
        raise ValueError(f"{path}: baseline did not report tiered-jit=0")

    result: dict[str, object] = {"file": path.name}
    for key in ("mips", "execMips"):
        number = float(values[key])
        if not math.isfinite(number) or number <= 0:
            raise ValueError(f"{path}: invalid {key}={values[key]!r}")
        result[key] = number
    for key in (
        "nativeInstructionsRetiredMeasured",
        "nativeRunsMeasured",
        "interpreterFallbacksMeasured",
    ):
        number = int(values[key])
        if number < 0:
            raise ValueError(f"{path}: invalid {key}={values[key]!r}")
        result[key] = number
    if result["nativeRunsMeasured"] <= 0:
        raise ValueError(f"{path}: no Native DBT runs were measured")
    result["meanInstructionsPerNativeRun"] = (
        result["nativeInstructionsRetiredMeasured"] / result["nativeRunsMeasured"]
    )
    return result


def median(rows: list[dict[str, object]], key: str) -> float:
    return float(statistics.median(float(row[key]) for row in rows))


def delta_percent(baseline: float, candidate: float) -> float:
    return ((candidate / baseline) - 1.0) * 100.0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--directory", type=Path, default=Path("."))
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--output", type=Path, default=Path("firmware-tiered-ab-summary.json"))
    args = parser.parse_args()
    if not 1 <= args.repeats <= 5:
        parser.error("--repeats must be in 1..5")

    directory = args.directory
    baseline = [
        read_run(directory / f"firmware-native-run-{index}.log", tiered=False)
        for index in range(1, args.repeats + 1)
    ]
    tiered = [
        read_run(directory / f"firmware-native-tiered-run-{index}.log", tiered=True)
        for index in range(1, args.repeats + 1)
    ]

    base_mips = median(baseline, "mips")
    tier_mips = median(tiered, "mips")
    base_exec = median(baseline, "execMips")
    tier_exec = median(tiered, "execMips")
    mips_delta = delta_percent(base_mips, tier_mips)
    exec_delta = delta_percent(base_exec, tier_exec)

    if mips_delta <= -5.0 or exec_delta <= -5.0:
        decision = "REGRESSION_KEEP_TIER2_DISABLED"
    elif mips_delta >= 5.0 and exec_delta >= 5.0:
        decision = "PROMISING_REQUIRES_FURTHER_VALIDATION"
    else:
        decision = "NO_CLEAR_GAIN_KEEP_TIER2_DISABLED"

    summary = {
        "repeats": args.repeats,
        "measurement": "uninstrumented throughput; detailed C++ timing is collected in separate profile steps",
        "baseline": {
            "runs": baseline,
            "medianMips": base_mips,
            "medianExecMips": base_exec,
            "medianInstructionsPerNativeRun": median(baseline, "meanInstructionsPerNativeRun"),
        },
        "tier2": {
            "runs": tiered,
            "medianMips": tier_mips,
            "medianExecMips": tier_exec,
            "medianInstructionsPerNativeRun": median(tiered, "meanInstructionsPerNativeRun"),
        },
        "tier2DeltaPercent": {
            "mips": mips_delta,
            "execMips": exec_delta,
        },
        "decision": decision,
    }
    args.output.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")

    print(f"Firmware Native DBT / Tier-2 A/B ({args.repeats} runs; medians)")
    print(f"Native default: mips={base_mips:.3f}, execMips={base_exec:.3f}")
    print(f"Tier-2 O2:      mips={tier_mips:.3f}, execMips={tier_exec:.3f}")
    print(f"Tier-2 delta:   mips={mips_delta:+.2f}%, execMips={exec_delta:+.2f}%")
    print(f"Decision:       {decision}")
    print(f"Summary:        {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
