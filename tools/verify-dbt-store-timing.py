#!/usr/bin/env python3
"""Validate generated Native DBT RAM-store diagnostic counters."""

from __future__ import annotations

import argparse
import re
from pathlib import Path

REQUIRED = (
    "native-ram-stores",
    "reservation-epoch-updates",
    "code-envelope-checks",
    "code-range-checks",
    "code-write-exits",
)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("log", type=Path)
    args = parser.parse_args()
    text = args.log.read_text(encoding="utf-8", errors="replace")
    rows = [line for line in text.splitlines() if "[rv64-dbt-timing]" in line]
    if not rows:
        raise SystemExit(f"{args.log}: no [rv64-dbt-timing] summary lines found")

    totals = {key: 0 for key in REQUIRED}
    for index, line in enumerate(rows, start=1):
        fields = dict(re.findall(r"([a-z][a-z0-9-]*)=(\d+)", line))
        missing = [key for key in REQUIRED if key not in fields]
        if missing:
            raise SystemExit(
                f"{args.log}: timing row {index} missing counters: {', '.join(missing)}"
            )
        values = {key: int(fields[key]) for key in REQUIRED}
        if values["native-ram-stores"] != values["reservation-epoch-updates"]:
            raise SystemExit(
                f"{args.log}: row {index}: each successful native RAM store must "
                "advance exactly one reservation epoch"
            )
        if values["native-ram-stores"] != values["code-envelope-checks"]:
            raise SystemExit(
                f"{args.log}: row {index}: every native RAM store must run the "
                "translated-code envelope guard"
            )
        if values["code-range-checks"] > values["code-envelope-checks"]:
            raise SystemExit(f"{args.log}: row {index}: code-range checks exceed envelope checks")
        if values["code-write-exits"] > values["code-range-checks"]:
            raise SystemExit(f"{args.log}: row {index}: code-write exits exceed range checks")
        for key, value in values.items():
            totals[key] += value

    if totals["native-ram-stores"] <= 0:
        raise SystemExit(f"{args.log}: no Native RAM stores were observed")
    print(f"Store diagnostic validation: PASS ({len(rows)} timing rows)")
    for key, value in totals.items():
        print(f"{key}={value}")
    print(
        "guard ratios: "
        f"range/envelope={totals['code-range-checks'] / totals['code-envelope-checks']:.6f}, "
        f"code-write/range={totals['code-write-exits'] / totals['code-range-checks']:.6f}"
        if totals["code-range-checks"]
        else "guard ratios: range/envelope=0, code-write/range=N/A"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
