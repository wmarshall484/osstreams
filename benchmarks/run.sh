#!/bin/bash
#
# OSStreams runtime benchmarks: build the SPL benchmark apps against a Streams
# install, run each one R times, record the environment and print a summary.
# See docs/modernization/BENCHMARKS.md.
#
# Usage: benchmarks/run.sh [options]
#
#   -i, --image IMAGE          Container image that provides the toolchain and
#                              (by default) the Streams install.
#                              Default: openstreams/streams-runtime:6.x86_64.release
#                              "none" runs directly on this machine (needs
#                              STREAMS_INSTALL, g++, java, taskset).
#   -s, --streams-install DIR  STREAMS_INSTALL to benchmark. With an image, a host
#                              directory given here is bind-mounted read-only at
#                              the same path. Default: the image's own install.
#   -r, --reps N               Repetitions per benchmark (default 5).
#   -p, --profile NAME         Workload size: default | smoke (smoke = counts / 50,
#                              for checking the harness, not for numbers).
#       --scale X              Multiply all tuple counts by X (default 1).
#   -b, --bench LIST           Comma-separated benchmark names (overrides --set).
#       --set NAME             Benchmark set: default | scheduler | all
#                              (default: default). "scheduler" is the threaded
#                              benchmarks, for changes to threaded ports, the
#                              dynamic threading model or elasticity; the sets
#                              are the last column of the table in lib/inner.sh.
#   -c, --cpus LIST            Pin the benchmark processes with taskset -c LIST
#                              (e.g. 1-3). Give at least 3 CPUs: threaded_dynamic
#                              and elastic_adapt run 3 busy threads. Default: no
#                              pinning.
#   -o, --out DIR              Output directory (default:
#                              benchmarks/results/<UTC time>-<label>).
#   -l, --label NAME           Label stored in the results (e.g. baseline, modern).
#       --install-commit SHA   Source commit the Streams install was built from
#                              (recorded in the metadata only).
#       --max-load X           Warn when the 1-minute load average is above X
#                              (default 0.5).
#       --require-idle         Abort instead of warning when the load is high.
#       --compare BASE         After the run, compare against BASE (results.json
#                              or a results directory) with compare.py; the exit
#                              status is compare.py's (non-zero on regression).
#       --threshold PCT        Regression threshold for --compare (default 5).
#       --skip-build           Reuse the binaries already built in --out.
#       --build-only           Build the apps and stop.
#       --sc-jobs N            Parallel make jobs for sc (default 2).
#       --extra-sc-flags STR   Extra sc flags for every app (recorded).
#       --timeout SECS         Per-run timeout (default 600).
#       --allocator NAME       Heap allocator of the PEs: STREAMS_ALLOCATOR=NAME
#                              (mimalloc or glibc; see
#                              system/impl/bin/streams-allocator). Default: the
#                              install's default, mimalloc where the image has
#                              it. Recorded either way.
#   -h, --help                 Show this help.
#
# Exit status: 0 ok, 1 build/run failure, 3 load too high with --require-idle,
# otherwise compare.py's status when --compare is given.

set -u
set -o pipefail

ORIG_ARGS=("$@")
BENCH_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_DIR="$(cd "$BENCH_DIR/.." && pwd)"

IMAGE="openstreams/streams-runtime:6.x86_64.release"
SI=""
REPS=5
PROFILE=default
SCALE=1
BENCHES=""
SET=default
CPUS=""
OUT=""
LABEL=""
INSTALL_COMMIT=""
MAX_LOAD=0.5
REQUIRE_IDLE=0
COMPARE=""
THRESHOLD=5
SKIP_BUILD=0
BUILD_ONLY=0
SC_JOBS=2
EXTRA_SC_FLAGS=""
RUN_TIMEOUT=600
ALLOCATOR=""

usage() { sed -n '2,/^# Exit status/p' "$0" | sed 's/^# \{0,1\}//'; exit "${1:-0}"; }
die() { echo "run.sh: ERROR: $*" >&2; exit 1; }

while [ $# -gt 0 ]; do
    case "$1" in
        -i|--image) IMAGE="$2"; shift 2 ;;
        -s|--streams-install) SI="$2"; shift 2 ;;
        -r|--reps) REPS="$2"; shift 2 ;;
        -p|--profile) PROFILE="$2"; shift 2 ;;
        --scale) SCALE="$2"; shift 2 ;;
        -b|--bench) BENCHES="$2"; shift 2 ;;
        --set) SET="$2"; shift 2 ;;
        -c|--cpus) CPUS="$2"; shift 2 ;;
        -o|--out) OUT="$2"; shift 2 ;;
        -l|--label) LABEL="$2"; shift 2 ;;
        --install-commit) INSTALL_COMMIT="$2"; shift 2 ;;
        --max-load) MAX_LOAD="$2"; shift 2 ;;
        --require-idle) REQUIRE_IDLE=1; shift ;;
        --compare) COMPARE="$2"; shift 2 ;;
        --threshold) THRESHOLD="$2"; shift 2 ;;
        --skip-build) SKIP_BUILD=1; shift ;;
        --build-only) BUILD_ONLY=1; shift ;;
        --sc-jobs) SC_JOBS="$2"; shift 2 ;;
        --extra-sc-flags) EXTRA_SC_FLAGS="$2"; shift 2 ;;
        --timeout) RUN_TIMEOUT="$2"; shift 2 ;;
        --allocator) ALLOCATOR="$2"; shift 2 ;;
        -h|--help) usage 0 ;;
        *) echo "run.sh: unknown option '$1'" >&2; usage 2 ;;
    esac
done

case "$PROFILE" in default|smoke) ;; *) die "--profile must be default or smoke" ;; esac
[ "$REPS" -ge 1 ] 2>/dev/null || die "--reps must be a positive integer"
command -v python3 >/dev/null 2>&1 || die "python3 is required on the host for the analysis"

if [ -z "$LABEL" ]; then
    if [ "$IMAGE" = none ]; then LABEL=native; else LABEL="$(basename "$IMAGE" | tr ':/' '--')"; fi
fi
LABEL="$(echo "$LABEL" | tr -c 'A-Za-z0-9._\n-' '_')"
[ -n "$OUT" ] || OUT="$BENCH_DIR/results/$(date -u +%Y%m%dT%H%M%SZ)-$LABEL"
mkdir -p "$OUT" || die "cannot create $OUT"
OUT="$(cd "$OUT" && pwd)"
if [ -n "$SI" ]; then
    [ -d "$SI" ] || [ "$IMAGE" != none ] || die "--streams-install $SI is not a directory"
    if [ -d "$SI" ]; then SI="$(cd "$SI" && pwd)"; fi
fi

# ---------------------------------------------------------------------------
# Load check: the numbers are only meaningful on an otherwise idle machine.
# ---------------------------------------------------------------------------
LOAD_START="$(cut -d' ' -f1-3 /proc/loadavg)"
LOAD1="$(echo "$LOAD_START" | cut -d' ' -f1)"
LOAD_HIGH=0
if awk -v l="$LOAD1" -v m="$MAX_LOAD" 'BEGIN { exit !(l > m) }'; then
    LOAD_HIGH=1
    {
        echo
        echo "################################################################################"
        echo "##  WARNING: 1-minute load average is $LOAD1 (> $MAX_LOAD) on $(nproc) CPUs."
        echo "##  Other work is running; results WILL be noisy and must not be used as"
        echo "##  official or baseline numbers. Re-run on an idle machine."
        echo "################################################################################"
        echo
    } >&2
    if [ "$REQUIRE_IDLE" = 1 ]; then
        echo "run.sh: aborting (--require-idle)" >&2
        exit 3
    fi
fi

# ---------------------------------------------------------------------------
# Host-side metadata (the container cannot see the git checkout or docker).
# ---------------------------------------------------------------------------
{
    echo "label=$LABEL"
    echo "date_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "hostname=$(hostname 2>/dev/null)"
    echo "harness_commit=$(git -C "$REPO_DIR" rev-parse HEAD 2>/dev/null)"
    echo "harness_branch=$(git -C "$REPO_DIR" rev-parse --abbrev-ref HEAD 2>/dev/null)"
    if [ -n "$(git -C "$REPO_DIR" status --porcelain -- benchmarks 2>/dev/null)" ]; then
        echo "harness_dirty=yes"
    else
        echo "harness_dirty=no"
    fi
    echo "install_commit=$INSTALL_COMMIT"
    echo "allocator_arg=$ALLOCATOR"
    echo "image=$IMAGE"
    if [ "$IMAGE" != none ]; then
        echo "image_id=$(docker image inspect --format '{{.Id}}' "$IMAGE" 2>/dev/null)"
        echo "image_digest=$(docker image inspect --format '{{join .RepoDigests " "}}' "$IMAGE" 2>/dev/null)"
    fi
    echo "streams_install_arg=$SI"
    echo "host_cpu_model=$(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2- | sed 's/^ *//')"
    echo "host_nproc=$(nproc)"
    echo "host_kernel=$(uname -r)"
    echo "loadavg_start=$LOAD_START"
    echo "load_high_at_start=$LOAD_HIGH"
    echo "max_load=$MAX_LOAD"
    echo "command=$0 $(printf '%q ' "${ORIG_ARGS[@]:-}")"
} > "$OUT/env.host.txt"

INNER_ARGS=(--out "$OUT" --reps "$REPS" --profile "$PROFILE" --scale "$SCALE"
            --sc-jobs "$SC_JOBS" --timeout "$RUN_TIMEOUT")
[ -n "$BENCHES" ] && INNER_ARGS+=(--bench "$BENCHES")
INNER_ARGS+=(--set "$SET")
[ -n "$CPUS" ] && INNER_ARGS+=(--cpus "$CPUS")
[ -n "$EXTRA_SC_FLAGS" ] && INNER_ARGS+=(--extra-sc-flags "$EXTRA_SC_FLAGS")
[ "$SKIP_BUILD" = 1 ] && INNER_ARGS+=(--skip-build)
[ "$BUILD_ONLY" = 1 ] && INNER_ARGS+=(--build-only)

echo "[bench] label=$LABEL image=$IMAGE install=${SI:-<image default>} benchmarks=${BENCHES:-set $SET} reps=$REPS profile=$PROFILE scale=$SCALE cpus=${CPUS:-<unpinned>} allocator=${ALLOCATOR:-<default>}"
echo "[bench] output: $OUT"

if [ "$IMAGE" = none ]; then
    if [ -n "$SI" ]; then export STREAMS_INSTALL="$SI"; fi
    if [ -n "$ALLOCATOR" ]; then export STREAMS_ALLOCATOR="$ALLOCATOR"; fi
    [ -n "${STREAMS_INSTALL:-}" ] || die "--image none needs --streams-install or STREAMS_INSTALL"
    bash "$BENCH_DIR/lib/inner.sh" "${INNER_ARGS[@]}"
    RC=$?
else
    command -v docker >/dev/null 2>&1 || die "docker not found (use --image none to run natively)"
    DOCKER_ARGS=(run --rm --init --network host
                 -v "$BENCH_DIR:$BENCH_DIR:ro" -v "$OUT:$OUT")
    if [ -n "$SI" ]; then
        DOCKER_ARGS+=(-v "$SI:$SI:ro" -e "STREAMS_INSTALL=$SI")
    fi
    if [ -n "$ALLOCATOR" ]; then
        DOCKER_ARGS+=(-e "STREAMS_ALLOCATOR=$ALLOCATOR")
    fi
    DOCKER_ARGS+=("$IMAGE" bash "$BENCH_DIR/lib/inner.sh")
    docker "${DOCKER_ARGS[@]}" "${INNER_ARGS[@]}"
    RC=$?
fi

echo "loadavg_end=$(cut -d' ' -f1-3 /proc/loadavg)" >> "$OUT/env.host.txt"
[ "$BUILD_ONLY" = 1 ] && exit "$RC"

if [ -s "$OUT/raw.jsonl" ]; then
    python3 "$BENCH_DIR/lib/analyze.py" "$OUT" || RC=1
else
    echo "run.sh: no results were produced" >&2
    exit 1
fi

if [ -n "$COMPARE" ]; then
    echo
    python3 "$BENCH_DIR/compare.py" --threshold "$THRESHOLD" "$COMPARE" "$OUT/results.json"
    CRC=$?
    [ "$RC" = 0 ] && RC=$CRC
fi
exit "$RC"
