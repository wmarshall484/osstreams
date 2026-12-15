#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
#
# The transport between PEs (TRANS), plain and with the data plane's TLS:
# transbench (src/cpp/MISC/Tools/Transport) runs a sender and a receiver, two
# processes pinned to one CPU each, over the loopback interface. Standalone SPL
# applications run in one PE and never use this transport (tcp_hop measures
# TCPSink -> TCPSource instead); see docs/modernization/BENCHMARKS.md.
#
# Usage: benchmarks/trans.sh [options] TRANSBENCH
#
#   TRANSBENCH        the transbench binary of the build to measure, e.g.
#                     build/objects/cpp/MISC/Tools/Transport/transbench
#   -r, --reps N      repetitions of each case (default 5)
#   -c, --cpus RX,TX  the receiver's and the sender's CPU (default 2,3)
#   -m, --modes LIST  plain, tls or plain,tls (default plain,tls; plain only
#                     for a build without data-plane TLS)
#   -o, --out FILE    the raw lines (default: none)
#
# Cases: throughput of 64 B, 1 KiB and 64 KiB messages (msgs/s, MB/s, CPU ns
# per message of both processes), and latency of 64 B messages at 20000/s
# (p50, p99, p99.9). Prints the median and the coefficient of variation of
# each metric.

set -u
set -o pipefail

REPS=5
CPUS=2,3
MODES=plain,tls
OUT=""
while [ $# -gt 0 ]; do
  case $1 in
    -r | --reps) REPS=$2; shift 2 ;;
    -c | --cpus) CPUS=$2; shift 2 ;;
    -m | --modes) MODES=$2; shift 2 ;;
    -o | --out) OUT=$2; shift 2 ;;
    -h | --help) sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) break ;;
  esac
done
[ $# -eq 1 ] || { echo "usage: $0 [options] TRANSBENCH" >&2; exit 2; }
BIN=$1
RX=${CPUS%,*}
TX=${CPUS#*,}
TMP=$(mktemp)
trap 'rm -f "$TMP"' EXIT

CASES=(
  "throughput 64 2000000"
  "throughput 1024 1000000"
  "throughput 65536 50000"
  "latency 64 100000 20000"
)

for mode in ${MODES//,/ }; do
  tls=""
  [ "$mode" = tls ] && tls=tls
  for c in "${CASES[@]}"; do
    for ((i = 1; i <= REPS; i++)); do
      # shellcheck disable=SC2086
      out=$("$BIN" $c rx-cpu="$RX" tx-cpu="$TX" $tls 2>&1)
      line=$(grep '^transbench ' <<< "$out") || {
        echo "transbench failed: $c $tls" >&2
        tail -n 5 <<< "$out" >&2
        exit 1
      }
      echo "$line" | tee -a "$TMP" > /dev/null
    done
  done
done
[ -z "$OUT" ] || cp "$TMP" "$OUT"

python3 - "$TMP" << 'PY'
import collections, statistics, sys

runs = collections.defaultdict(lambda: collections.defaultdict(list))
for line in open(sys.argv[1]):
    f = line.split()
    kv = dict(x.split("=", 1) for x in f[2:])
    key = "%s size=%s tls=%s" % (f[1], kv["size"], kv["tls"])
    for k, v in kv.items():
        if k not in ("size", "tls", "msgs", "rate"):
            runs[key][k].append(float(v))
for key in runs:
    parts = []
    for k, vs in runs[key].items():
        m = statistics.median(vs)
        cv = statistics.pstdev(vs) / statistics.mean(vs) * 100 if len(vs) > 1 and statistics.mean(vs) else 0
        parts.append("%s=%.6g (cv %.1f%%)" % (k, m, cv))
    print("%-34s %s" % (key, "  ".join(parts)))
PY
