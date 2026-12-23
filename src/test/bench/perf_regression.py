#!/usr/bin/env python3
"""Compare perf_probe.py JSON outputs against a stored baseline.

The nightly perf-baseline job writes one `<label>-probe.json` per scenario into
a directory, then calls this script with the previous run's baseline file. It
fails the job on:
  * any probe reporting errors > 0
  * an rps drop beyond --max-rps-drop-pct against the same label
  * a p99 rise beyond both a relative and an absolute floor, because loopback
    p99 is noisy at millisecond scale and a pure percentage gate would flap

When no baseline exists yet the script only establishes it (exit 0). A baseline
is never overwritten by a failing run, so the reference stays at the last
good run.
"""

import argparse
import glob
import json
import os
import sys


def load_probes(directory, pattern):
    probes = {}
    for path in sorted(glob.glob(os.path.join(directory, pattern))):
        try:
            with open(path, encoding="utf-8") as fh:
                record = json.load(fh)
        except (OSError, ValueError) as exc:
            print(f"ERROR: cannot read probe {path}: {exc}", file=sys.stderr)
            sys.exit(2)
        if not isinstance(record, dict) or "rps" not in record:
            continue
        label = str(record.get("label") or os.path.basename(path))
        probes[label] = record
    return probes


def load_baseline(path):
    if not path or not os.path.exists(path):
        return {}
    try:
        with open(path, encoding="utf-8") as fh:
            data = json.load(fh)
    except (OSError, ValueError) as exc:
        print(f"ERROR: cannot read baseline {path}: {exc}", file=sys.stderr)
        sys.exit(2)
    return data if isinstance(data, dict) else {}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--current-dir", required=True, help="directory of current *-probe.json files")
    parser.add_argument("--pattern", default="*-probe.json", help="glob inside --current-dir")
    parser.add_argument("--baseline", default="", help="previous baseline JSON (optional)")
    parser.add_argument("--write-baseline", default="", help="write the merged healthy baseline here")
    parser.add_argument("--max-rps-drop-pct", type=float, default=20.0,
                        help="fail when current rps is below baseline by more than this percent")
    parser.add_argument("--max-p99-rise-pct", type=float, default=100.0,
                        help="fail when current p99 exceeds baseline by more than this percent")
    parser.add_argument("--p99-floor-ms", type=float, default=5.0,
                        help="absolute millisecond allowance added to the p99 limit")
    args = parser.parse_args()

    current = load_probes(args.current_dir, args.pattern)
    if not current:
        print(f"ERROR: no probe JSON files found in {args.current_dir} matching {args.pattern}", file=sys.stderr)
        return 2

    baseline = load_baseline(args.baseline)
    violations = []

    print(f"{'label':<24} {'rps':>10} {'base rps':>10} {'p99 ms':>9} {'base p99':>9} {'errors':>7}  status")
    for label in sorted(current):
        rec = current[label]
        rps = float(rec.get("rps", 0.0))
        p99 = float(rec.get("p99_ms", 0.0))
        errors = int(rec.get("errors", 0))
        base = baseline.get(label) if isinstance(baseline.get(label), dict) else None
        status = "ok"
        if errors > 0:
            violations.append(f"{label}: reported {errors} errors")
            status = "FAIL(errors)"
        if base is not None:
            base_rps = float(base.get("rps", 0.0))
            base_p99 = float(base.get("p99_ms", 0.0))
            min_rps = base_rps * (1.0 - args.max_rps_drop_pct / 100.0)
            if rps < min_rps:
                violations.append(
                    f"{label}: rps {rps:.1f} is below baseline {base_rps:.1f} by more than "
                    f"{args.max_rps_drop_pct:.0f}% (limit {min_rps:.1f})")
                status = "FAIL(rps)"
            p99_limit = max(base_p99 * (1.0 + args.max_p99_rise_pct / 100.0), base_p99 + args.p99_floor_ms)
            if p99 > p99_limit:
                violations.append(
                    f"{label}: p99 {p99:.3f}ms exceeds baseline {base_p99:.3f}ms limit {p99_limit:.3f}ms")
                status = "FAIL(p99)"
        else:
            status = "new" if baseline else "baseline"
        print(f"{label:<24} {rps:>10.1f} {float(base.get('rps', 0.0)) if base else 0.0:>10.1f} "
              f"{p99:>9.3f} {float(base.get('p99_ms', 0.0)) if base else 0.0:>9.3f} {errors:>7d}  {status}")

    if not baseline:
        print("no previous baseline: reporting only")
    if violations:
        print("PERF REGRESSION FAILED")
        for violation in violations:
            print(f"  - {violation}")
        return 1

    if args.write_baseline:
        merged = dict(baseline)
        for label, rec in current.items():
            merged[label] = rec
        parent = os.path.dirname(args.write_baseline)
        if parent:
            os.makedirs(parent, exist_ok=True)
        tmp = args.write_baseline + ".tmp"
        with open(tmp, "w", encoding="utf-8") as fh:
            json.dump(merged, fh, indent=2, sort_keys=True)
            fh.write("\n")
        os.replace(tmp, args.write_baseline)
        print(f"baseline written: {args.write_baseline}")
    print("PERF REGRESSION OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
