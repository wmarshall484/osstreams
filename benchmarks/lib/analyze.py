#!/usr/bin/env python3
"""Summarize a benchmark run directory produced by benchmarks/run.sh.

Reads <dir>/raw.jsonl (one JSON object per run, printed by the SPL apps and
tagged by lib/inner.sh) plus <dir>/env.host.txt and <dir>/env.inner.txt, and
writes <dir>/results.json (the input of compare.py) and <dir>/summary.md.
The Markdown summary is also printed to stdout.

Standard library only.
"""

import json
import math
import os
import statistics
import sys

SCHEMA = "osstreams-bench/1"

# metric -> (unit, better, gated, shown in the Markdown table)
THROUGHPUT_METRICS = {
    "tuples_per_sec": ("tuples/s", "higher", True, True),
    "cpu_ns_per_tuple": ("ns", "lower", False, True),
}
LATENCY_METRICS = {
    "p50_ns": ("ns", "lower", False, True),
    "p90_ns": ("ns", "lower", False, False),
    "p99_ns": ("ns", "lower", True, True),
    "p999_ns": ("ns", "lower", False, True),
    "max_ns": ("ns", "lower", False, False),
    "mean_ns": ("ns", "lower", False, False),
}
# Per-benchmark changes to which metrics are gated. Where p99 is set by OS
# scheduling noise rather than by the runtime, gate p90 instead:
# - latency_fused: the path takes about 120 ns; p99 ranged from 659 ns to 67 us
#   across runs of the same install (CV 141%).
# - latency_tcp: p99 ranged from 308 us to 2.0 ms across same-boot runs of the
#   same install, while p90 stayed within 21-27 us.
# - threaded_elastic also gates CPU time per tuple: its scheduler threads have
#   no work and must stay idle, and threads that poll or are woken for nothing
#   cost CPU even where they do not slow the source thread down.
GATE_OVERRIDES = {
    "latency_fused": {"p99_ns": False, "p90_ns": True},
    "latency_tcp": {"p99_ns": False, "p90_ns": True},
    "threaded_elastic": {"cpu_ns_per_tuple": True},
}
METRIC_LABELS = {
    "tuples_per_sec": "throughput",
    "cpu_ns_per_tuple": "CPU/tuple",
    "p50_ns": "p50",
    "p90_ns": "p90",
    "p99_ns": "p99",
    "p999_ns": "p99.9",
    "max_ns": "max",
    "mean_ns": "mean",
}


def read_kv(path):
    env = {}
    if not os.path.exists(path):
        return env
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            line = line.rstrip("\n")
            if "=" in line:
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip()
    return env


def stats(values):
    vals = [float(v) for v in values]
    n = len(vals)
    mean = statistics.fmean(vals)
    stdev = statistics.stdev(vals) if n >= 2 else 0.0
    return {
        "n": n,
        "values": vals,
        "median": statistics.median(vals),
        "min": min(vals),
        "max": max(vals),
        "mean": mean,
        "stdev": stdev,
        "cv": (stdev / mean) if mean else 0.0,
    }


def fmt_value(metric, v):
    if v is None or (isinstance(v, float) and math.isnan(v)):
        return "-"
    if metric == "tuples_per_sec":
        return "%.3f M/s" % (v / 1e6)
    if metric == "cpu_ns_per_tuple":
        return "%.1f ns" % v
    # latencies
    if v >= 1e6:
        return "%.2f ms" % (v / 1e6)
    if v >= 1e3:
        return "%.1f us" % (v / 1e3)
    return "%.0f ns" % v


def load_runs(path):
    runs = []
    with open(path, encoding="utf-8") as f:
        for lineno, line in enumerate(f, 1):
            line = line.strip()
            if not line:
                continue
            try:
                runs.append(json.loads(line))
            except json.JSONDecodeError as e:
                print("analyze.py: %s:%d: bad JSON (%s): %s" % (path, lineno, e, line[:200]),
                      file=sys.stderr)
                runs.append({"bench": "?", "error": "unparseable result line"})
    return runs


def summarize(runs):
    order = []
    by_bench = {}
    for r in runs:
        b = r.get("bench", "?")
        if b not in by_bench:
            by_bench[b] = []
            order.append(b)
        by_bench[b].append(r)

    out = {}
    for b in order:
        rs = by_bench[b]
        ok = [r for r in rs if "error" not in r]
        errs = [r for r in rs if "error" in r]
        kind = ok[0]["kind"] if ok else "unknown"
        entry = {
            "kind": kind,
            "runs": len(rs),
            "errors": len(errs),
            "error_messages": sorted({str(r.get("error")) for r in errs}),
            "workload": {},
            "metrics": {},
        }
        for key in ("count", "warmup", "rate"):
            vals = sorted({r[key] for r in rs if key in r})
            if vals:
                entry["workload"][key] = vals[0] if len(vals) == 1 else vals
        if kind == "throughput":
            for r in ok:
                if r.get("tuples"):
                    r["cpu_ns_per_tuple"] = float(r.get("cpu_ns", 0)) / float(r["tuples"])
            spec = THROUGHPUT_METRICS
        elif kind == "latency":
            spec = LATENCY_METRICS
        else:
            spec = {}
        for m, (unit, better, gated, _shown) in spec.items():
            vals = [r[m] for r in ok if m in r]
            if not vals:
                continue
            s = stats(vals)
            gated = GATE_OVERRIDES.get(b, {}).get(m, gated)
            s.update({"unit": unit, "better": better, "gated": gated})
            entry["metrics"][m] = s
        out[b] = entry
    return out


def markdown(results):
    env = results["env"]
    lines = []
    lines.append("## OSStreams benchmarks: %s" % results["label"])
    lines.append("")
    meta = [
        ("date (UTC)", env.get("date_utc")),
        ("image", env.get("image")),
        ("STREAMS_INSTALL", env.get("streams_install")),
        ("install commit", env.get("install_commit") or None),
        ("runtime lib sha256", (env.get("runtime_lib_sha256") or "")[:16] or None),
        ("compiler", env.get("cxx")),
        ("generated code", env.get("generated_cxx_std")),
        ("CPU", "%s (%s CPUs)" % (env.get("cpu_model"), env.get("nproc"))),
        ("pinning", env.get("taskset_cpus") or "none"),
        ("profile / scale / reps", "%s / %s / %s" % (env.get("profile"), env.get("scale"),
                                                    env.get("reps"))),
        ("load avg start / end", "%s / %s" % (env.get("loadavg_start"), env.get("loadavg_end"))),
        ("harness commit", "%s%s" % ((env.get("harness_commit") or "")[:12],
                                     " (dirty)" if env.get("harness_dirty") == "yes" else "")),
    ]
    for k, v in meta:
        if v and "None" not in v:
            lines.append("- %s: %s" % (k, v))
    if env.get("load_high_at_start") == "1":
        lines.append("")
        lines.append("**WARNING: the machine was loaded when this run started "
                     "(load %s); do not use these numbers as a baseline.**"
                     % env.get("loadavg_start"))
    if env.get("profile") == "smoke":
        lines.append("")
        lines.append("**Smoke profile: tiny workloads for checking the harness; "
                     "the numbers are not meaningful.**")
    lines.append("")
    lines.append("| benchmark | metric | median | min | max | CV | runs |")
    lines.append("|---|---|---:|---:|---:|---:|---:|")
    for b, e in results["benchmarks"].items():
        spec = THROUGHPUT_METRICS if e["kind"] == "throughput" else LATENCY_METRICS
        shown = [m for m, v in spec.items()
                 if (v[3] or e["metrics"].get(m, {}).get("gated")) and m in e["metrics"]]
        if not shown:
            lines.append("| %s | - | FAILED | | | | %d/%d |" % (b, 0, e["runs"]))
            continue
        for m in shown:
            s = e["metrics"][m]
            runs = "%d" % s["n"] if not e["errors"] else "%d (%d failed)" % (s["n"], e["errors"])
            label = METRIC_LABELS[m] + (" *" if s["gated"] else "")
            lines.append("| %s | %s | %s | %s | %s | %.1f%% | %s |" % (
                b, label, fmt_value(m, s["median"]), fmt_value(m, s["min"]),
                fmt_value(m, s["max"]), 100.0 * s["cv"], runs))
    lines.append("")
    lines.append("`*` = gated by compare.py (median throughput, and CPU/tuple for "
                 "threaded_elastic; median p99 latency, p90 for latency_fused and latency_tcp). "
                 "CV = stdev/mean over the runs.")
    return "\n".join(lines) + "\n"


def main(argv):
    if len(argv) != 2 or argv[1] in ("-h", "--help"):
        print("usage: analyze.py RESULT_DIR", file=sys.stderr)
        return 2
    d = argv[1]
    raw = os.path.join(d, "raw.jsonl")
    if not os.path.exists(raw):
        print("analyze.py: %s not found" % raw, file=sys.stderr)
        return 2
    env = {}
    env.update(read_kv(os.path.join(d, "env.inner.txt")))
    env.update(read_kv(os.path.join(d, "env.host.txt")))
    runs = load_runs(raw)
    results = {
        "schema": SCHEMA,
        "label": env.get("label", os.path.basename(os.path.abspath(d))),
        "env": env,
        "benchmarks": summarize(runs),
    }
    with open(os.path.join(d, "results.json"), "w", encoding="utf-8") as f:
        json.dump(results, f, indent=2, sort_keys=False)
        f.write("\n")
    md = markdown(results)
    with open(os.path.join(d, "summary.md"), "w", encoding="utf-8") as f:
        f.write(md)
    print(md)
    print("results: %s" % os.path.join(d, "results.json"))
    failed = sum(e["errors"] for e in results["benchmarks"].values())
    if failed:
        print("analyze.py: %d run(s) failed" % failed, file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
