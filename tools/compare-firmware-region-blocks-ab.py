#!/usr/bin/env python3
"""Summarize repeated actual-firmware Native DBT region-size A/B runs."""

from __future__ import annotations

import argparse
import json
import math
import re
import statistics
from pathlib import Path

FIELDS = ("mips", "execMips")


def read_run(path: Path, expected_blocks: int | None = None) -> dict[str, object]:
    raw = path.read_text(encoding="utf-8", errors="replace")
    text = re.sub(r"\x1b\[[0-9;]*m", "", raw)
    config = re.findall(r"\[rv64-dbt-config\].*?region-blocks=(\d+)", text)
    if expected_blocks is not None:
        if not config or any(int(value) != expected_blocks for value in config):
            raise ValueError(
                f"{path}: expected region-blocks={expected_blocks}, observed={config[-5:]}"
            )
    if "nativeOptIn=true" not in text:
        raise ValueError(f"{path}: Native DBT opt-in was not confirmed")
    if "validation=PASS" not in text:
        raise ValueError(f"{path}: firmware validation did not pass")
    if not re.search(r"tiered-jit=0", text):
        raise ValueError(f"{path}: Tier-2 must remain disabled")

    result: dict[str, object] = {"file": path.name}
    for field in FIELDS:
        values = re.findall(rf"(?m)^{field}=([0-9]+(?:\.[0-9]+)?)\s*$", text)
        if not values:
            raise ValueError(f"{path}: missing final {field} summary")
        value = float(values[-1])
        if not math.isfinite(value) or value <= 0:
            raise ValueError(f"{path}: invalid {field}={value}")
        result[field] = value
    return result


def stats(rows: list[dict[str, object]], field: str) -> dict[str, float]:
    values = [float(row[field]) for row in rows]
    mean = statistics.mean(values)
    return {
        "median": float(statistics.median(values)),
        "min": min(values),
        "max": max(values),
        "cvPercent": statistics.pstdev(values) / mean * 100.0 if mean else 0.0,
    }


def delta(base: float, candidate: float) -> float:
    return (candidate / base - 1.0) * 100.0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--directory", type=Path, default=Path("."))
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--output", type=Path, default=Path("firmware-region-blocks-ab-summary.json"))
    args = parser.parse_args()
    if not 1 <= args.repeats <= 5:
        parser.error("--repeats must be in 1..5")

    directory = args.directory
    results: dict[str, object] = {}
    runs_by_blocks: dict[int, list[dict[str, object]]] = {}
    for blocks in (16, 32, 64, 128):
        runs_by_blocks[blocks] = [
            read_run(
                directory / f"firmware-native-region-blocks-{blocks}-run-{i}.log",
                expected_blocks=blocks,
            )
            for i in range(1, args.repeats + 1)
        ]

    baseline = runs_by_blocks[16]
    baseline_mips = stats(baseline, "mips")["median"]
    baseline_exec = stats(baseline, "execMips")["median"]
    for blocks, runs in runs_by_blocks.items():
        mips = stats(runs, "mips")
        exec_mips = stats(runs, "execMips")
        results[str(blocks)] = {
            "runs": runs,
            "mips": mips,
            "execMips": exec_mips,
            "deltaVsDefault16Percent": {
                "mips": delta(baseline_mips, mips["median"]),
                "execMips": delta(baseline_exec, exec_mips["median"]),
            },
        }

    decision = "NO_CLEAR_GAIN"
    candidates = [
        (blocks, row)
        for blocks, row in results.items()
        if blocks != "16"
        for row in [row]
    ]
    promising = [
        blocks for blocks, row in candidates
        if row["deltaVsDefault16Percent"]["mips"] >= 5.0
        and row["deltaVsDefault16Percent"]["execMips"] >= 5.0
        and row["mips"]["cvPercent"] <= 15.0
        and row["execMips"]["cvPercent"] <= 15.0
    ]
    if promising:
        decision = "PROMISING_REQUIRES_FURTHER_VALIDATION"

    summary = {
        "repeats": args.repeats,
        "measurement": "uninstrumented actual-firmware Native DBT; O1 IR and O1 codegen",
        "baseline16": {
            "runs": baseline,
            "mips": stats(baseline, "mips"),
            "execMips": stats(baseline, "execMips"),
        },
        "regionBlocks": results,
        "decision": decision,
        "promisingCandidates": promising,
    }
    args.output.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")

    print(f"Actual-firmware Native DBT region-size A/B ({args.repeats} repeats)")
    print(f"Baseline 16: MIPS={baseline_mips:.3f}, execMips={baseline_exec:.3f}")
    for blocks, row in results.items():
        print(
            f"blocks={blocks:>3}: MIPS={row['mips']['median']:.3f} "
            f"(CV={row['mips']['cvPercent']:.2f}%), "
            f"execMips={row['execMips']['median']:.3f} "
            f"(CV={row['execMips']['cvPercent']:.2f}%), "
            f"delta={row['deltaVsDefault16Percent']['mips']:+.2f}%/"
            f"{row['deltaVsDefault16Percent']['execMips']:+.2f}%"
        )
    print(f"Decision: {decision}")
    print(f"Summary: {args.output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
