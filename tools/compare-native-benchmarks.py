#!/usr/bin/env python3
"""Compare interpreter and Native DBT medians and report measurement stability."""

from __future__ import annotations

import math
import re
import sys
from pathlib import Path

VARIANCE_WARNING_THRESHOLD_PERCENT = 15.0


def read_statistic(path: Path, name: str) -> float:
    text = path.read_text(encoding="utf-8", errors="replace")
    matches = re.findall(
        rf"^{re.escape(name)}=([0-9]+(?:\.[0-9]+)?)\s*$",
        text,
        flags=re.MULTILINE,
    )
    if matches:
        value = float(matches[-1])
    else:
        # Native stderr diagnostics can interleave with Java stdout printf.
        # The statistic key may be followed by diagnostic text, with its
        # numeric value emitted on a later standalone line.
        lines = text.splitlines()
        prefix = f"{name}="
        value = None
        for index, line in enumerate(lines):
            if not line.startswith(prefix):
                continue
            for candidate in lines[index + 1:index + 33]:
                if re.match(r"^statistics[A-Za-z0-9_]*=", candidate):
                    break
                numeric = re.fullmatch(r"\s*([0-9]+(?:\.[0-9]+)?)\s*", candidate)
                if numeric:
                    value = float(numeric.group(1))
                    break
            if value is not None:
                break
        if value is None:
            raise RuntimeError(f"{name} was not found in {path}")
    if not math.isfinite(value):
        raise RuntimeError(f"Invalid {name} in {path}: {value}")
    return value

def read_statistics(path: Path) -> dict[str, float]:
    names = (
        "statisticsSamples",
        "statisticsMeanMips",
        "statisticsMedianMips",
        "statisticsStdDevMips",
        "statisticsMinMips",
        "statisticsMaxMips",
    )
    values = {name: read_statistic(path, name) for name in names}
    if values["statisticsSamples"] < 1:
        raise RuntimeError(f"No benchmark samples were recorded in {path}")
    if values["statisticsMeanMips"] <= 0 or values["statisticsMedianMips"] <= 0:
        raise RuntimeError(f"Non-positive MIPS statistics in {path}")
    if values["statisticsStdDevMips"] < 0 or values["statisticsMinMips"] <= 0:
        raise RuntimeError(f"Invalid spread statistics in {path}")
    if values["statisticsMinMips"] > values["statisticsMedianMips"]:
        raise RuntimeError(f"Median is below minimum in {path}")
    if values["statisticsMedianMips"] > values["statisticsMaxMips"]:
        raise RuntimeError(f"Median is above maximum in {path}")
    return values


def coefficient_of_variation(values: dict[str, float]) -> float:
    return values["statisticsStdDevMips"] / values["statisticsMeanMips"] * 100.0


def main() -> int:
    if len(sys.argv) not in (3, 4):
        print(
            "Usage: compare-native-benchmarks.py <interpreter-log> <native-log> [output]",
            file=sys.stderr,
        )
        return 2

    interpreter = read_statistics(Path(sys.argv[1]))
    native = read_statistics(Path(sys.argv[2]))
    interpreter_cv = coefficient_of_variation(interpreter)
    native_cv = coefficient_of_variation(native)
    speedup = native["statisticsMedianMips"] / interpreter["statisticsMedianMips"]
    high_variance = max(interpreter_cv, native_cv) > VARIANCE_WARNING_THRESHOLD_PERCENT
    stability = "HIGH_VARIANCE" if high_variance else "WITHIN_THRESHOLD"

    lines = [
        f"interpreterSamples={int(interpreter['statisticsSamples'])}",
        f"interpreterMeanMips={interpreter['statisticsMeanMips']:.6f}",
        f"interpreterMedianMips={interpreter['statisticsMedianMips']:.6f}",
        f"interpreterStdDevMips={interpreter['statisticsStdDevMips']:.6f}",
        f"interpreterCoefficientOfVariationPercent={interpreter_cv:.3f}",
        f"nativeSamples={int(native['statisticsSamples'])}",
        f"nativeMeanMips={native['statisticsMeanMips']:.6f}",
        f"nativeMedianMips={native['statisticsMedianMips']:.6f}",
        f"nativeStdDevMips={native['statisticsStdDevMips']:.6f}",
        f"nativeCoefficientOfVariationPercent={native_cv:.3f}",
        f"varianceWarningThresholdPercent={VARIANCE_WARNING_THRESHOLD_PERCENT:.1f}",
        f"benchmarkStability={stability}",
        f"nativeSpeedup={speedup:.6f}",
    ]
    report = "\n".join(lines) + "\n"
    print(report, end="")
    if len(sys.argv) == 4:
        Path(sys.argv[3]).write_text(report, encoding="utf-8")

    if high_variance:
        print(
            "Warning: benchmark variance exceeds the reporting threshold; "
            "use the median as an indicative result and repeat under controlled load.",
            file=sys.stderr,
        )
    if native["statisticsMedianMips"] <= interpreter["statisticsMedianMips"]:
        print(
            "Native DBT did not outperform the interpreter for this fixed workload.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (OSError, RuntimeError, ValueError) as error:
        print(f"Benchmark comparison failed: {error}", file=sys.stderr)
        raise SystemExit(1)
