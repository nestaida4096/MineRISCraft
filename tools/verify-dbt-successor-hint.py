#!/usr/bin/env python3
"""Require the opt-in Native DBT successor hint to be exercised by CTest."""
from __future__ import annotations
import argparse
from pathlib import Path

def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("log", type=Path)
    args = parser.parse_args()
    text = args.log.read_text(encoding="utf-8", errors="replace")
    hits = [line for line in text.splitlines() if "[rv64-dbt] successor-hint-hit " in line]
    if not hits:
        raise SystemExit(f"{args.log}: successor cache recorded zero hits")
    print(f"Successor-cache exercise: PASS (hits={len(hits)})")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
