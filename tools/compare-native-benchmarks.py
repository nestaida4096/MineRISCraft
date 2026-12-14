#!/usr/bin/env python3
"""Compare the medians from paired Native DBT and Sedna Interpreter runs."""

from __future__ import annotations

import re
import sys
from pathlib import Path


def read_median(path: Path) -> float:
    text = path.read_text(encoding="utf-8", errors="replace")
    matches = re.findall(
        r"^statisticsMedianMips=([0-9]+(?:\.[0-9]+)?)\s*$",
        text,
        flags=re.MULTILINE,
    )
    if not matches:
        raise RuntimeError(f"statisticsMedianMips was not found in {path}")
    value = float(matches[-1])
    if value <= 0:
        raise RuntimeError(f"Invalid MIPS median in {path}: {value}")
    return value


def main() -> int:
    if len(sys.argv) not in (3, 4):
        print(
            "Usage: compare-native-benchmarks.py <interpreter-log> <native-log> [output]",
            file=sys.stderr,
        )
        return 2

    interpreter = read_median(Path(sys.argv[1]))
    native = read_median(Path(sys.argv[2]))
    speedup = native / interpreter
    lines = [
        f"interpreterMedianMips={interpreter:.6f}",
        f"nativeMedianMips={native:.6f}",
        f"nativeSpeedup={speedup:.6f}",
    ]
    report = "\n".join(lines) + "\n"
    print(report, end="")
    if len(sys.argv) == 4:
        Path(sys.argv[3]).write_text(report, encoding="utf-8")

    if native <= interpreter:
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
