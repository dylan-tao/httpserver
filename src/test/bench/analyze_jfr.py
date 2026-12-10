#!/usr/bin/env python3
"""Aggregate jdk.ObjectAllocationSample weights by allocation site.

The profile JFC throttles ObjectAllocationSample at 300/s, so each event's
`weight` is an estimated byte count rather than an exact allocation. The
ranking by site is still the right way to find hot allocation paths.
"""

import argparse
import json
import os
import subprocess
import sys
from collections import defaultdict


def jfr_binary():
    java_home = os.environ.get("JAVA_HOME", "")
    candidate = os.path.join(java_home, "bin", "jfr") if java_home else "jfr"
    if os.path.isfile(candidate):
        return candidate
    return "jfr"


def frame_label(frame):
    method = frame.get("method") or {}
    owner = method.get("type") or {}
    name = (owner.get("name") or "?").replace("\\/", "/")
    simple = name.rsplit("/", 1)[-1]
    return f"{simple}.{method.get('name', '?')}"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("recording", help="path to the .jfr file")
    ap.add_argument("--events", default="jdk.ObjectAllocationSample")
    ap.add_argument("--top", type=int, default=25)
    ap.add_argument("--depth", type=int, default=2,
                    help="stack frames attributed to the allocation site")
    args = ap.parse_args()

    if not os.path.isfile(args.recording):
        ap.error(f"recording not found: {args.recording}")

    raw = subprocess.check_output([
        jfr_binary(), "print", "--events", args.events,
        "--json", "--stack-depth", str(args.depth + 3), args.recording,
    ], text=True)
    events = (json.loads(raw).get("recording") or {}).get("events") or []

    total = 0
    by_site = defaultdict(lambda: [0, 0])
    by_class = defaultdict(int)
    for event in events:
        values = event.get("values") or {}
        weight = int(values.get("weight") or 0)
        total += weight
        obj = values.get("objectClass") or {}
        cls = (obj.get("name") or "?").replace("\\/", "/")
        by_class[cls] += weight
        frames = ((values.get("stackTrace") or {}).get("frames") or [])
        site = " -> ".join(frame_label(f) for f in frames[:args.depth]) or "<unknown>"
        by_site[site][0] += weight
        by_site[site][1] += 1

    mib = 1024 * 1024
    print(f"events={len(events)}  sampled_allocation={total / mib:.1f} MiB")
    print(f"{'MiB':>9} {'pct':>6} {'samples':>8}  allocation site")
    for site, (weight, count) in sorted(by_site.items(), key=lambda e: -e[1][0])[:args.top]:
        print(f"{weight / mib:9.1f} {100.0 * weight / total if total else 0:5.1f}% {count:8d}  {site}")

    print()
    print(f"{'MiB':>9} {'pct':>6}  allocated class")
    for cls, weight in sorted(by_class.items(), key=lambda e: -e[1])[:args.top]:
        print(f"{weight / mib:9.1f} {100.0 * weight / total if total else 0:5.1f}%  {cls}")

    if not events:
        print("no ObjectAllocationSample events; check the JFR settings", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
