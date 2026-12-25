#!/usr/bin/env python3
"""Compare paired, uninstrumented actual-firmware successor-hint A/B runs."""
from __future__ import annotations
import argparse, json, math, re, statistics
from pathlib import Path

FIELDS = ("mips", "execMips")

def read_run(path: Path, expected_hint: int) -> dict[str, object]:
    raw = path.read_text(encoding="utf-8", errors="replace")
    text = re.sub(r"\x1b\[[0-9;]*m", "", raw)
    configs = re.findall(r"\[rv64-dbt-config\].*?opt=(O1).*?codegen-opt=(O1).*?successor-hint=(\d+).*?tiered-jit=(\d+).*?region-blocks=(\d+)", text)
    if not configs or any((int(h), int(t), int(b)) != (expected_hint, 0, 16) for _, _, h, t, b in configs):
        raise ValueError(f"{path}: expected O1/O1 successor-hint={expected_hint}, tiered-jit=0, region-blocks=16; observed={configs[-5:]}")
    if "nativeOptIn=true" not in text:
        raise ValueError(f"{path}: Native DBT opt-in was not confirmed")
    if "validation=PASS" not in text:
        raise ValueError(f"{path}: firmware validation did not pass")
    row: dict[str, object] = {"file": path.name}
    for field in FIELDS:
        values = re.findall(rf"(?m)^{field}=([0-9]+(?:\.[0-9]+)?)\s*$", text)
        if not values:
            raise ValueError(f"{path}: missing final {field} summary")
        value = float(values[-1])
        if not math.isfinite(value) or value <= 0:
            raise ValueError(f"{path}: invalid {field}={value}")
        row[field] = value
    return row

def stats(rows: list[dict[str, object]], field: str) -> dict[str, float]:
    values = [float(r[field]) for r in rows]
    mean = statistics.mean(values)
    return {"median": float(statistics.median(values)), "min": min(values), "max": max(values),
            "cvPercent": statistics.pstdev(values) / mean * 100.0 if mean else 0.0}

def pct(base: float, candidate: float) -> float:
    return (candidate / base - 1.0) * 100.0

def main() -> int:
    p=argparse.ArgumentParser()
    p.add_argument("--directory",type=Path,default=Path("."))
    p.add_argument("--repeats",type=int,default=3)
    p.add_argument("--output",type=Path,default=Path("firmware-successor-hint-ab-summary.json"))
    a=p.parse_args()
    if not 1 <= a.repeats <= 5: p.error("--repeats must be in 1..5")
    off=[read_run(a.directory/f"firmware-successor-off-run-{i}.log",0) for i in range(1,a.repeats+1)]
    on=[read_run(a.directory/f"firmware-successor-on-run-{i}.log",1) for i in range(1,a.repeats+1)]
    result={}
    for field in FIELDS:
        base=stats(off,field); candidate=stats(on,field)
        result[field]={"baseline":base,"successorHint":candidate,"deltaPercent":pct(base["median"],candidate["median"])}
    gains=all(result[f]["deltaPercent"] >= 5.0 and result[f]["successorHint"]["cvPercent"] <= 15.0 for f in FIELDS)
    decision="MEETS_LOCAL_5_PERCENT_GATE" if gains else "NO_CLEAR_GAIN"
    summary={"repeats":a.repeats,"platform":"current GitHub Actions runner","workload":"actual firmware, uninstrumented, O1/O1, region-blocks=16, Tier-2 off",
             "baselineSuccessorHint":0,"candidateSuccessorHint":1,"offRuns":off,"onRuns":on,"metrics":result,"decision":decision}
    a.output.write_text(json.dumps(summary,indent=2)+"\n",encoding="utf-8")
    for f in FIELDS:
        r=result[f]
        print(f"{f}: OFF median={r['baseline']['median']:.3f} CV={r['baseline']['cvPercent']:.2f}% | ON median={r['successorHint']['median']:.3f} CV={r['successorHint']['cvPercent']:.2f}% | delta={r['deltaPercent']:+.2f}%")
    print(f"Decision: {decision}")
    print(f"Summary: {a.output}")
    return 0
if __name__=="__main__":
    raise SystemExit(main())
