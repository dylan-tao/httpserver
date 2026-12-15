#!/usr/bin/env python3
"""Keep-alive load probe with RSS/CPU sampling (no external deps).

CPU is measured as the delta of `ps -o time` over wall-clock time, i.e.
instantaneous CPU of the sampled process. The previous `ps -o %cpu` is a
lifetime average and badly understates a short load window (JVM startup +
idle are folded in).

Clients are threads by default; with --processes > 1 the same total
concurrency is split across independent OS processes to get past Python's
GIL (a single process saturates around 4-5k RPS on tiny responses).
"""

import argparse
import concurrent.futures
import http.client
import json
import multiprocessing
import os
import ssl
import statistics
import subprocess
import threading
import time
from urllib.parse import urlsplit


def parse_cpu_time(value):
    """parse ps -o time= output: 'M:SS.ss' or 'H:MM:SS.ss' -> seconds"""
    parts = value.strip().split(':')
    if len(parts) == 3:
        return int(parts[0]) * 3600 + int(parts[1]) * 60 + float(parts[2])
    if len(parts) == 2:
        return int(parts[0]) * 60 + float(parts[1])
    return float(parts[0])


def jstat_sample(pid):
    out = subprocess.check_output(
        ["jstat", "-gc", str(pid)], text=True
    ).strip().splitlines()
    cols = out[-1].split()
    if len(cols) < 16:
        return None
    s0c, s1c, s0u, s1u, ec, eu, oc, ou = (float(x) for x in cols[:8])
    # JDK 25 jstat -gc: 19 columns. YGC=12, YGCT=13, FGC=14, FGCT=15, GCT=18.
    return (
        (s0u + s1u + eu + ou) / 1024.0,
        (s0c + s1c + ec + oc) / 1024.0,
        float(cols[12]),
        float(cols[13]),
        float(cols[14]),
        float(cols[18]),  # total GC time (was FGCT, missing concurrent GC)
    )


def fd_count(pid):
    try:
        out = subprocess.check_output(
            ["lsof", "-p", str(pid), "-Fn"], text=True, stderr=subprocess.DEVNULL
        )
        return sum(1 for line in out.splitlines() if line.startswith("f"))
    except Exception:
        return 0


def sample_process(pid, stop, samples):
    # baseline read so the first recorded sample already has a valid delta
    prev_cpu = None
    prev_wall = None
    try:
        line = subprocess.check_output(
            ["ps", "-o", "time=", "-p", str(pid)], text=True
        ).strip()
        prev_cpu = parse_cpu_time(line)
        prev_wall = time.monotonic()
    except Exception:
        pass
    while not stop.is_set():
        try:
            out = subprocess.check_output(
                ["ps", "-o", "rss=,time=", "-p", str(pid)], text=True
            ).strip()
            rss_kb, cpu_time_str = out.split()
            cpu_time = parse_cpu_time(cpu_time_str)
            wall = time.monotonic()
            cpu_pct = 0.0
            if prev_cpu is not None and wall > prev_wall:
                cpu_pct = (cpu_time - prev_cpu) / (wall - prev_wall) * 100.0
            prev_cpu, prev_wall = cpu_time, wall
            heap = jstat_sample(pid)
            if heap is None:
                heap = (0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
            samples.append((float(rss_kb) / 1024.0, cpu_pct, *heap, fd_count(pid)))
        except Exception:
            pass
        stop.wait(1.0)


def request_once(conn, method, path, headers):
    headers = dict(headers)
    headers["Connection"] = "keep-alive"
    conn.request(method, path, headers=headers)
    resp = conn.getresponse()
    while True:
        chunk = resp.read(65536)
        if not chunk:
            break
    return resp.status


def make_connection(parts, insecure):
    host = parts.hostname
    port = parts.port or (443 if parts.scheme == "https" else 80)
    if parts.scheme == "https":
        context = ssl._create_unverified_context() if insecure else None
        return http.client.HTTPSConnection(host, port, timeout=10, context=context)
    return http.client.HTTPConnection(host, port, timeout=10)


def worker(url, seconds, warmup, headers, paths, insecure):
    """one keep-alive connection running for the whole window; returns its own results"""
    parts = urlsplit(url)
    default_path = parts.path or "/"
    if parts.query:
        default_path += "?" + parts.query
    conn = make_connection(parts, insecure)
    deadline = time.perf_counter() + warmup + seconds
    warmup_end = time.perf_counter() + warmup
    ok = 0
    errors = 0
    latencies = []
    index = 0
    while time.perf_counter() < deadline:
        path = paths[index % len(paths)] if paths else default_path
        index += 1
        t0 = time.perf_counter()
        try:
            status = request_once(conn, "GET", path, headers)
            if status != 200:
                errors += 1
            elif t0 < warmup_end:
                pass
            else:
                ok += 1
                latencies.append((time.perf_counter() - t0) * 1000.0)
        except Exception:
            errors += 1
            try:
                conn.close()
            except Exception:
                pass
            conn = make_connection(parts, insecure)
    try:
        conn.close()
    except Exception:
        pass
    return (ok, errors, latencies)


def process_worker(url, seconds, warmup, headers, paths, insecure, count):
    """run `count` connections concurrently inside one OS process (threads share the GIL,
    but the process as a whole runs in parallel with other processes)"""
    with concurrent.futures.ThreadPoolExecutor(max_workers=count) as pool:
        futures = [pool.submit(worker, url, seconds, warmup, headers, paths, insecure)
                   for _ in range(count)]
        return [f.result() for f in futures]


def percentile(values, p):
    if not values:
        return 0.0
    s = sorted(values)
    k = min(len(s) - 1, int(len(s) * p))
    return round(s[k], 3)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", required=True)
    ap.add_argument("--seconds", type=float, default=10)
    ap.add_argument("--warmup", type=float, default=2)
    ap.add_argument("--concurrency", type=int, default=16)
    ap.add_argument("--pid", type=int, default=0)
    ap.add_argument("--label", default="probe")
    ap.add_argument("--header", action="append", default=[], metavar="K:V")
    ap.add_argument("--paths", default="", help="comma separated paths, cycled per request")
    ap.add_argument("--insecure", action="store_true", help="skip TLS certificate verification")
    ap.add_argument("--processes", type=int, default=1,
                    help="client OS processes (default 1); >1 bypasses the GIL")
    args = ap.parse_args()

    headers = {}
    for item in args.header:
        key, value = item.split(":", 1)
        headers[key.strip()] = value.strip()
    paths = [p.strip() for p in args.paths.split(",") if p.strip()]

    processes = max(1, min(args.processes, args.concurrency))
    samples = []
    stop = threading.Event()
    sampler = None
    if args.pid:
        sampler = threading.Thread(
            target=sample_process, args=(args.pid, stop, samples), daemon=True
        )
        sampler.start()

    task = (args.url, args.seconds, args.warmup, headers, paths, args.insecure)
    if processes == 1:
        with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as pool:
            futures = [pool.submit(worker, *task) for _ in range(args.concurrency)]
            results = [f.result() for f in futures]
    else:
        # split total concurrency across processes; each process runs its share
        # concurrently via threads. all processes run the same wall-clock window,
        # so total_ok / seconds is a correct aggregate RPS.
        per = [args.concurrency // processes + (1 if i < args.concurrency % processes else 0)
               for i in range(processes)]
        per = [n for n in per if n > 0]
        with multiprocessing.Pool(processes=len(per)) as pool:
            groups = pool.starmap(process_worker, [(*task, n) for n in per])
        results = [r for group in groups for r in group]

    stop.set()
    if sampler:
        sampler.join(timeout=2)

    total_ok = sum(r[0] for r in results)
    total_err = sum(r[1] for r in results)
    all_lat = [x for r in results for x in r[2]]
    rss = round(sum(s[0] for s in samples) / len(samples), 2) if samples else None
    cpu = round(sum(s[1] for s in samples) / len(samples), 2) if samples else None
    heap_used = round(sum(s[2] for s in samples) / len(samples), 2) if samples else None
    heap_committed = round(sum(s[3] for s in samples) / len(samples), 2) if samples else None
    ygc_delta = int(samples[-1][4] - samples[0][4]) if len(samples) > 1 else 0
    fgc_delta = int(samples[-1][6] - samples[0][6]) if len(samples) > 1 else 0
    # jstat_sample slot 5 now carries total GC time (jstat column 18, GCT);
    # the old [5]+[7] summed YGCT+FGCT and missed concurrent GC pauses.
    gc_time_delta = round(samples[-1][5] - samples[0][5], 3) if len(samples) > 1 else 0.0
    fd_avg = round(sum(s[8] for s in samples) / len(samples), 1) if samples else None
    fd_max = max(s[8] for s in samples) if samples else None
    print(json.dumps({
        "label": args.label,
        "url": args.url,
        "seconds": args.seconds,
        "concurrency": args.concurrency,
        "processes": processes,
        "requests": total_ok,
        "rps": round(total_ok / args.seconds, 1),
        "errors": total_err,
        "p50_ms": percentile(all_lat, 0.50),
        "p95_ms": percentile(all_lat, 0.95),
        "p99_ms": percentile(all_lat, 0.99),
        "avg_rss_mb": rss,
        "avg_cpu_pct": cpu,
        "avg_heap_used_mb": heap_used,
        "avg_heap_committed_mb": heap_committed,
        "ygc_delta": ygc_delta,
        "fgc_delta": fgc_delta,
        "gc_time_delta_s": gc_time_delta,
        "avg_fd": fd_avg,
        "max_fd": fd_max,
    }, sort_keys=True))


if __name__ == "__main__":
    main()
