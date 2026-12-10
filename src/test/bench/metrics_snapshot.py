#!/usr/bin/env python3
"""One-shot RSS / heap / GC snapshot for a JVM pid."""

import argparse
import json
import subprocess


def ps_metrics(pid):
    out = subprocess.check_output(["ps", "-o", "rss=,%cpu=", "-p", str(pid)], text=True).strip()
    rss_kb, cpu = out.split()
    return float(rss_kb) / 1024.0, float(cpu)


def gc_metrics(pid):
    out = subprocess.check_output(["jstat", "-gc", str(pid)], text=True).strip().splitlines()
    if len(out) < 2:
        return None
    cols = out[-1].split()
    if len(cols) < 16:
        return None
    s0c, s1c, s0u, s1u, ec, eu, oc, ou = (float(x) for x in cols[:8])
    ygc, ygct = float(cols[12]), float(cols[13])
    fgc, fgct = float(cols[14]), float(cols[15])
    return {
        "heap_used_mb": round((s0u + s1u + eu + ou) / 1024.0, 2),
        "heap_committed_mb": round((s0c + s1c + ec + oc) / 1024.0, 2),
        "ygc": int(ygc),
        "fgc": int(fgc),
        "gc_time_s": round(ygct + fgct, 3),
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pid", type=int, required=True)
    ap.add_argument("--label", default="snapshot")
    args = ap.parse_args()

    rss, cpu = ps_metrics(args.pid)
    result = {"label": args.label, "avg_rss_mb": round(rss, 2), "avg_cpu_pct": cpu}
    gc = gc_metrics(args.pid)
    if gc:
        result.update(gc)
    print(json.dumps(result, sort_keys=True))


if __name__ == "__main__":
    main()
