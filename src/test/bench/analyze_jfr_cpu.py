#!/usr/bin/env python3
"""Summarize JFR CPU-time / execution samples and GC pauses."""

import argparse
import json
import os
import subprocess
import sys
from collections import defaultdict


def jfr_binary():
    java_home = os.environ.get("JAVA_HOME", "")
    candidate = os.path.join(java_home, "bin", "jfr") if java_home else "jfr"
    return candidate if os.path.isfile(candidate) else "jfr"


def frame_label(frame):
    method = frame.get("method") or {}
    owner = method.get("type") or {}
    name = (owner.get("name") or "?").replace("\\/", "/")
    return f"{name.rsplit('/', 1)[-1]}.{method.get('name', '?')}"


def events_of(jfr, event):
    raw = subprocess.check_output([
        jfr_binary(), "print", "--events", event, "--json",
        "--stack-depth", "12", jfr,
    ], text=True)
    return (json.loads(raw).get("recording") or {}).get("events") or []


def print_samples(jfr, event, top):
    events = events_of(jfr, event)
    by_site = defaultdict(int)
    for ev in events:
        frames = ((ev.get("values") or {}).get("stackTrace") or {}).get("frames") or []
        site = " -> ".join(frame_label(f) for f in frames[:3]) or "<unknown>"
        by_site[site] += 1
    print(f"\n{event}: {len(events)} samples")
    print(f"{'samples':>8}  top stack")
    for site, count in sorted(by_site.items(), key=lambda e: -e[1])[:top]:
        print(f"{count:8d}  {site}")


def duration_ms(value):
    if isinstance(value, (int, float)):
        return float(value) / 1_000_000.0
    text = str(value)
    if text.startswith("PT") and text.endswith("S"):
        return float(text[2:-1]) * 1000.0
    return 0.0


def print_gc_pauses(jfr):
    events = events_of(jfr, "jdk.GCPhasePause")
    durations = []
    for ev in events:
        value = (ev.get("values") or {}).get("duration")
        if value is not None:
            durations.append(duration_ms(value))
    if not durations:
        print("\njdk.GCPhasePause: none")
        return
    print(f"\njdk.GCPhasePause: {len(durations)} pauses, total {sum(durations):.1f}ms, "
          f"max {max(durations):.1f}ms")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("recording")
    ap.add_argument("--top", type=int, default=20)
    args = ap.parse_args()
    if not os.path.isfile(args.recording):
        ap.error(f"recording not found: {args.recording}")
    print_samples(args.recording, "jdk.CPUTimeSample", args.top)
    print_samples(args.recording, "jdk.ExecutionSample", args.top)
    print_gc_pauses(args.recording)
    return 0


if __name__ == "__main__":
    sys.exit(main())
