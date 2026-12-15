#!/usr/bin/env python3
"""Regression gate for the OSStreams benchmarks.

    compare.py [options] BASE NEW

BASE and NEW are results.json files written by benchmarks/run.sh (or the run
directories that contain them). For every benchmark the medians of NEW are
compared with BASE. A gated metric (median throughput, median p99 latency by
default; the exceptions are GATE_OVERRIDES in lib/analyze.py) is a REGRESSION
when it gets worse by more than

    limit = threshold + noise_k * sqrt(cv_base^2 + cv_new^2)

i.e. the fixed threshold (default 5%) plus the noise band implied by the
run-to-run coefficient of variation of both sides. Ungated metrics are
reported but never fail the gate.

Benchmarks that NEW did not select (run.sh --bench) are reported as skipped.

Exit status: 0 no regression, 1 regression (or a benchmark failed/missing in
NEW), 2 usage error or incomparable inputs (different workloads; --force
overrides).

Standard library only.
"""

import argparse
import json
import math
import os
import sys

# Environment keys that should match for a like-for-like comparison.
ENV_WARN_KEYS = ("hostname", "cpu_model", "nproc", "taskset_cpus", "kernel",
                 "scaling_governor", "reps", "allocator")
ENV_FATAL_KEYS = ("profile", "scale")


def load(path):
    if os.path.isdir(path):
        path = os.path.join(path, "results.json")
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, json.JSONDecodeError) as e:
        print("compare.py: cannot read %s: %s" % (path, e), file=sys.stderr)
        sys.exit(2)
    if not str(data.get("schema", "")).startswith("osstreams-bench/"):
        print("compare.py: %s is not a benchmark results file" % path, file=sys.stderr)
        sys.exit(2)
    return data


def fmt(metric, v):
    if v is None:
        return "-"
    if metric == "tuples_per_sec":
        return "%.3f M/s" % (v / 1e6)
    if metric == "cpu_ns_per_tuple":
        return "%.1f ns" % v
    if v >= 1e6:
        return "%.2f ms" % (v / 1e6)
    if v >= 1e3:
        return "%.1f us" % (v / 1e3)
    return "%.0f ns" % v


def main():
    ap = argparse.ArgumentParser(
        description="Compare two benchmark results files; non-zero exit on regression.")
    ap.add_argument("base", help="baseline results.json (or its directory)")
    ap.add_argument("new", help="candidate results.json (or its directory)")
    ap.add_argument("--threshold", type=float, default=5.0,
                    help="allowed slowdown in percent beyond the noise band (default 5)")
    ap.add_argument("--noise-k", type=float, default=1.0,
                    help="multiplier for the CV noise band; 0 = fixed threshold only "
                         "(default 1)")
    ap.add_argument("--gate", default="",
                    help="comma-separated extra metrics to gate, e.g. p50_ns,p999_ns,"
                         "cpu_ns_per_tuple (default: those marked gated in BASE)")
    ap.add_argument("--allow-missing", action="store_true",
                    help="do not fail when a BASE benchmark is missing or failed in NEW")
    ap.add_argument("--force", action="store_true",
                    help="compare even if the workloads (counts, rate, profile) differ")
    args = ap.parse_args()

    base = load(args.base)
    new = load(args.new)
    extra_gates = {g.strip() for g in args.gate.split(",") if g.strip()}
    thr = args.threshold / 100.0

    print("## Benchmark comparison: %s -> %s" % (base.get("label"), new.get("label")))
    print()
    print("Gate: median worse by more than %.1f%% + %.1f x sqrt(CV_base^2 + CV_new^2)."
          % (args.threshold, args.noise_k))

    incomparable = False
    benv, nenv = base.get("env", {}), new.get("env", {})
    for k in ENV_FATAL_KEYS + ENV_WARN_KEYS:
        if benv.get(k) != nenv.get(k):
            fatal = k in ENV_FATAL_KEYS
            print("%s: %s differs: base=%r new=%r" % ("ERROR" if fatal else "warning", k,
                                                     benv.get(k), nenv.get(k)))
            incomparable = incomparable or fatal
    for label, env in (("base", benv), ("new", nenv)):
        if env.get("load_high_at_start") == "1":
            print("warning: %s run started on a loaded machine (load %s)"
                  % (label, env.get("loadavg_start")))
        if env.get("profile") == "smoke":
            print("warning: %s is a smoke run; numbers are not meaningful" % label)
    print()

    rows = []
    failures = []
    # Benchmarks deliberately left out of NEW (run.sh --bench) are skipped;
    # anything else that is missing or has no successful run is a failure.
    selected = nenv.get("selected_benchmarks")
    selected = set(selected.split(",")) if selected else None
    for b, be in base["benchmarks"].items():
        ne = new["benchmarks"].get(b)
        if ne is None and selected is not None and b not in selected:
            rows.append((b, "-", "-", "-", "-", "-", "skipped (not selected in NEW)"))
            continue
        if ne is None or not ne.get("metrics"):
            why = "missing in NEW" if ne is None else "all runs failed in NEW"
            rows.append((b, "-", "-", "-", "-", "-", "FAILED (%s)" % why))
            if not args.allow_missing:
                failures.append("%s: %s" % (b, why))
            continue
        if be.get("workload") != ne.get("workload"):
            print("%s: %s workload differs: base=%s new=%s" % (
                "warning" if args.force else "ERROR", b, be.get("workload"), ne.get("workload")))
            incomparable = True
        if ne.get("errors"):
            msg = "%d of %d runs failed in NEW" % (ne["errors"], ne["runs"])
            if not args.allow_missing:
                failures.append("%s: %s" % (b, msg))
        for m, bs in be.get("metrics", {}).items():
            ns = ne["metrics"].get(m)
            if ns is None:
                continue
            gated = bs.get("gated", False) or m in extra_gates
            bmed, nmed = bs["median"], ns["median"]
            if not bmed:
                continue
            delta = (nmed - bmed) / bmed
            worse = -delta if bs.get("better") == "higher" else delta
            noise = args.noise_k * math.sqrt(bs.get("cv", 0.0) ** 2 + ns.get("cv", 0.0) ** 2)
            limit = thr + noise
            if worse > limit:
                status = "REGRESSION" if gated else "worse"
                if gated:
                    failures.append("%s %s: %+.1f%% (limit %.1f%%)" % (b, m, 100 * delta,
                                                                      100 * limit))
            elif worse < -limit:
                status = "improved"
            elif worse > thr:
                status = "ok (within noise)"
            else:
                status = "ok"
            rows.append((b, m + (" *" if gated else ""), fmt(m, bmed), fmt(m, nmed),
                         "%+.1f%%" % (100 * delta), "%.1f%%" % (100 * limit), status))

    for b in new["benchmarks"]:
        if b not in base["benchmarks"]:
            rows.append((b, "-", "-", "-", "-", "-", "new (not in BASE)"))

    print("| benchmark | metric | base median | new median | delta | limit | status |")
    print("|---|---|---:|---:|---:|---:|---|")
    for r in rows:
        print("| %s |" % " | ".join(r))
    print()
    print("`*` = gated metric. delta > 0 means a larger number "
          "(better for throughput, worse for latency).")
    print()

    if incomparable and not args.force:
        print("RESULT: INCOMPARABLE (different workloads or profile; use --force to override)")
        return 2
    if failures:
        print("RESULT: FAIL")
        for f in failures:
            print("  - " + f)
        return 1
    print("RESULT: PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
