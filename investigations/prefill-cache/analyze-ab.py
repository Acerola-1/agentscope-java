#!/usr/bin/env python3
"""Aggregate TodoAbExperiment JSONL results per mode."""
import json
import statistics
import sys
from pathlib import Path

out = Path.home() / "agentscope-3/docs/prefill-cache/ab-results"
modes = ["baseline", "keepFull", "receipt"]
for mode in modes:
    calls = []
    summaries = []
    for f in sorted(out.glob(f"{mode}-r*.jsonl")):
        for line in f.read_text().splitlines():
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            if row.get("summary"):
                summaries.append(row)
            else:
                calls.append(row)
    if not summaries:
        continue
    print(f"\n===== {mode} ({len(summaries)} runs) =====")
    for s in summaries:
        bodies = sorted((out / f"bodies-{mode}-{s['run']}").glob("*.json"))
        writes = -1
        if bodies:
            counts = {}
            for bf in bodies:
                d = json.loads(bf.read_text())
                for m in d["messages"]:
                    if m.get("role") != "assistant":
                        continue
                    for tc in m.get("tool_calls") or []:
                        tid = tc.get("id")
                        name = tc.get("function", {}).get("name")
                        if tid and name:
                            counts[tid] = name
            writes = sum(1 for n in counts.values() if n == "todo_write")
            s["writeFileCalls"] = sum(1 for n in counts.values() if n == "write_file")
            s["todoWrites"] = writes
        print(
            f"  {s['run']}: total={s['totalMs']/1000:.1f}s calls={s['calls']} "
            f"todoWrites={s['todoWrites']} writeFile={s.get('writeFileCalls', '?')} filesOk={s['filesOk']}/6 "
            f"cachedRatio={s['cachedSum']/max(s['promptSum'],1):.1%} "
            f"err={s['error'][:80]}"
        )
    ok = [s for s in summaries if not s["error"]]
    if ok:
        print(
            f"  mean total={statistics.mean(s['totalMs'] for s in ok)/1000:.1f}s  "
            f"mean calls={statistics.mean(s['calls'] for s in ok):.1f}  "
            f"mean todoWrites={statistics.mean(s['todoWrites'] for s in ok):.1f}  "
            f"overall cachedRatio={sum(s['cachedSum'] for s in ok)/max(sum(s['promptSum'] for s in ok),1):.1%}"
        )
    ttfts = [c["ttftMs"] for c in calls if c["ttftMs"] > 0]
    if ttfts:
        print(
            f"  TTFT ms: mean={statistics.mean(ttfts):.0f} median={statistics.median(ttfts):.0f} "
            f"p90={sorted(ttfts)[int(len(ttfts)*0.9)-1]} n={len(ttfts)}"
        )
    # LCP analysis: divergence relative to previous request size
    ratios = []
    for f in sorted(out.glob(f"{mode}-r*.jsonl")):
        rows = [json.loads(l) for l in f.read_text().splitlines() if l.strip()]
        seqs = [r for r in rows if not r.get("summary")]
        for prev, cur in zip(seqs, seqs[1:]):
            if prev["bodyChars"] > 0:
                ratios.append(cur["lcp"] / prev["bodyChars"])
    if ratios:
        print(
            f"  LCP/prevBody: mean={statistics.mean(ratios):.1%} "
            f"min={min(ratios):.1%} n={len(ratios)}"
        )
