#!/bin/bash
#
# Benchmark driver that runs WHERE THE STREAMS INSTALL IS (normally inside the
# container started by benchmarks/run.sh). Builds the SPL benchmark apps with
# sc, runs them round-robin R times and appends one JSON line per run to
# $OUT/raw.jsonl. Needs only bash, coreutils, grep, sed, awk (and taskset when
# pinning), so it works in the CentOS 7 legacy images and in Ubuntu images.
#
# Invoked by run.sh; see `run.sh --help` for the user-facing options.

set -u
set -o pipefail

OUT=""
REPS=5
PROFILE=default
SCALE=1
BENCHES=""
SET=default
CPUS=""
SC_JOBS=2
EXTRA_SC_FLAGS=""
SKIP_BUILD=0
BUILD_ONLY=0
RUN_TIMEOUT=600
BASE_PORT=23100

usage() {
    sed -n '2,12p' "$0"
    exit 2
}

while [ $# -gt 0 ]; do
    case "$1" in
        --out) OUT="$2"; shift 2 ;;
        --reps) REPS="$2"; shift 2 ;;
        --profile) PROFILE="$2"; shift 2 ;;
        --scale) SCALE="$2"; shift 2 ;;
        --bench) BENCHES="$2"; shift 2 ;;
        --set) SET="$2"; shift 2 ;;
        --cpus) CPUS="$2"; shift 2 ;;
        --sc-jobs) SC_JOBS="$2"; shift 2 ;;
        --extra-sc-flags) EXTRA_SC_FLAGS="$2"; shift 2 ;;
        --skip-build) SKIP_BUILD=1; shift ;;
        --build-only) BUILD_ONLY=1; shift ;;
        --timeout) RUN_TIMEOUT="$2"; shift 2 ;;
        --base-port) BASE_PORT="$2"; shift 2 ;;
        -h|--help) usage ;;
        *) echo "inner.sh: unknown option $1" >&2; usage ;;
    esac
done

HERE="$(cd "$(dirname "$0")" && pwd)"
SPL_SRC="$(cd "$HERE/../spl" && pwd)"

die() { echo "inner.sh: ERROR: $*" >&2; exit 1; }
log() { echo "[bench] $*"; }

[ -n "$OUT" ] || die "--out is required"
[ -n "${STREAMS_INSTALL:-}" ] || die "STREAMS_INSTALL is not set"
[ -x "$STREAMS_INSTALL/bin/sc" ] || die "no sc at $STREAMS_INSTALL/bin/sc"
export PATH="$STREAMS_INSTALL/bin:$PATH"
if [ -z "${JAVA_HOME:-}" ]; then
    JAVA_BIN="$(command -v java || true)"
    [ -n "$JAVA_BIN" ] || die "JAVA_HOME is not set and no java on PATH (the standalone launcher needs it)"
    JAVA_HOME="$(dirname "$(dirname "$(readlink -f "$JAVA_BIN")")")"
    export JAVA_HOME
fi
if [ -n "$CPUS" ]; then
    command -v taskset >/dev/null 2>&1 || die "--cpus given but taskset is not installed"
fi

mkdir -p "$OUT/build" "$OUT/logs"
RAW="$OUT/raw.jsonl"

# ---------------------------------------------------------------------------
# Benchmark table.
#   name | mode (single|pair) | main composite(s) | sc flags | count | warmup | extra args | sets
# For pair mode the first composite is the receiver (prints the result) and
# the second the sender. Counts are for the "default" profile; "smoke" divides
# them by 50. --scale multiplies the result. Sized for roughly 2-5 s of timed
# work per run on current server hardware. "sets" lists the sets (--set) the
# benchmark belongs to: "default" runs when no --set or --bench is given,
# "scheduler" is for changes to the threading models (threaded ports, dynamic
# threading, elasticity).
# ---------------------------------------------------------------------------
BENCH_TABLE='
fused_pipeline|single|bench::FusedPipeline|-k|30000000|3000000|bench=fused_pipeline|default
fused_pipeline_nofacade|single|bench::FusedPipeline||30000000|3000000|bench=fused_pipeline_nofacade|default
fused_pipeline_strings|single|bench::FusedPipelineStrings||8000000|800000||default
threaded_port|single|bench::ThreadedPort|-k|20000000|2000000||default,scheduler
threaded_dynamic|single|bench::ThreadedDynamic|-k|10000000|1000000||default,scheduler
threaded_elastic|single|bench::ThreadedElastic|-k|30000000|3000000||default,scheduler
windowed_aggregate|single|bench::WindowedAggregate|-k|10000000|1000000|keys=4096|default
latency_fused|single|bench::LatencyFused|-k|250000|25000|rate=50000|default
latency_threaded|single|bench::LatencyThreaded|-k|250000|25000|rate=50000|default,scheduler
elastic_adapt|single|bench::ElasticAdapt|-k|8500000|3000000|rounds=1000|scheduler
tcp_hop|pair|bench::TcpHopReceiver,bench::TcpHopSender|-k|20000000|2000000||default
latency_tcp|pair|bench::TcpLatencyReceiver,bench::TcpLatencySender|-k|250000|25000|rate=50000|default
'

ALL_NAMES="$(echo "$BENCH_TABLE" | awk -F'|' 'NF>1 {print $1}')"
ALL_SETS="$(echo "$BENCH_TABLE" | awk -F'|' 'NF>1 {print $8}' | tr ',' '\n' | sort -u)"
if [ -z "$BENCHES" ]; then
    if [ "$SET" = all ]; then
        SELECTED="$ALL_NAMES"
    else
        echo "$ALL_SETS" | grep -qx "$SET" || die "unknown set '$SET' (known: all $(echo $ALL_SETS))"
        SELECTED="$(echo "$BENCH_TABLE" | awk -F'|' -v s="$SET" \
            'NF>1 { n = split($8, a, ","); for (i = 1; i <= n; i++) if (a[i] == s) print $1 }')"
    fi
else
    SELECTED="$(echo "$BENCHES" | tr ',' '\n' | sed '/^$/d')"
    for b in $SELECTED; do
        echo "$ALL_NAMES" | grep -qx "$b" || die "unknown benchmark '$b' (known: $(echo $ALL_NAMES))"
    done
fi

case "$PROFILE" in
    default) DIVISOR=1 ;;
    smoke) DIVISOR=50 ;;
    *) die "unknown profile '$PROFILE' (default|smoke)" ;;
esac

field() { # field <name> <index 1-based>
    echo "$BENCH_TABLE" | awk -F'|' -v n="$1" -v i="$2" '$1 == n {print $i}'
}

scaled() { # scaled <count>: apply profile divisor and --scale, minimum 1000
    awk -v c="$1" -v d="$DIVISOR" -v s="$SCALE" 'BEGIN { v = int(c / d * s); if (v < 1000) v = 1000; printf "%d\n", v }'
}

# Output dir for a composite: one per (bench, composite) because the same
# composite can be built with different sc flags (FusedPipeline with and
# without facade tuples).
appdir() { # appdir <bench> <composite>
    echo "$OUT/build/$1/$(echo "$2" | sed 's/.*:://')"
}

# ---------------------------------------------------------------------------
# Environment probe (key=value lines; run.sh turns them into JSON).
# ---------------------------------------------------------------------------
probe_env() {
    local f="$OUT/env.inner.txt"
    {
        echo "streams_install=$STREAMS_INSTALL"
        echo "streams_product=$(tr '\n' ' ' < "$STREAMS_INSTALL/.product" 2>/dev/null)"
        echo "streams_version=$(grep '^streams.version=' "$STREAMS_INSTALL/etc/release.properties" 2>/dev/null | cut -d= -f2)"
        echo "runtime_lib_sha256=$(sha256sum "$STREAMS_INSTALL/lib/libstreams-spl-runtime.so" 2>/dev/null | cut -c1-64)"
        if [ -f "$STREAMS_INSTALL/build.json" ]; then
            echo "install_build_json=$(tr '\n' ' ' < "$STREAMS_INSTALL/build.json")"
        fi
        echo "cxx=$(${CXX:-g++} --version 2>/dev/null | head -1)"
        echo "java=$("$JAVA_HOME/bin/java" -version 2>&1 | grep -v '^Picked up' | head -1)"
        echo "glibc=$(ldd --version 2>/dev/null | head -1)"
        # The heap allocator of the PEs: what streams-allocator preloads for STREAMS_ALLOCATOR and
        # the install's default, else (installs from before it) glibc's, unless the environment
        # preloads mimalloc itself.
        local alloc_helper="$STREAMS_INSTALL/system/impl/bin/streams-allocator" alloc_lib=""
        if [ -x "$alloc_helper" ]; then
            alloc_lib="$("$alloc_helper" 2>&1)" || alloc_lib="error: $alloc_lib"
        fi
        case "$alloc_lib:${LD_PRELOAD:-}" in
            error:*) echo "allocator=$alloc_lib" ;;
            *libmimalloc*) echo "allocator=mimalloc" ;;
            *) echo "allocator=glibc" ;;
        esac
        echo "allocator_env=STREAMS_ALLOCATOR=${STREAMS_ALLOCATOR:-} LD_PRELOAD=${LD_PRELOAD:-}"
        echo "os=$(. /etc/os-release 2>/dev/null && echo "$PRETTY_NAME")"
        echo "kernel=$(uname -r)"
        echo "cpu_model=$(grep -m1 'model name' /proc/cpuinfo | cut -d: -f2- | sed 's/^ *//')"
        echo "nproc=$(nproc)"
        echo "cpus_allowed=$(grep Cpus_allowed_list /proc/self/status | awk '{print $2}')"
        echo "scaling_governor=$(cat /sys/devices/system/cpu/cpu0/cpufreq/scaling_governor 2>/dev/null)"
        echo "loadavg_inner_start=$(cut -d' ' -f1-3 /proc/loadavg)"
        echo "taskset_cpus=$CPUS"
        echo "profile=$PROFILE"
        echo "scale=$SCALE"
        echo "reps=$REPS"
        echo "extra_sc_flags=$EXTRA_SC_FLAGS"
        echo "xsd_shim=$XSD_SHIM"
        echo "bench_set=$([ -n "$BENCHES" ] && echo "-" || echo "$SET")"
        echo "selected_benchmarks=$(echo $SELECTED | tr ' ' ',')"
    } > "$f"
}

# ---------------------------------------------------------------------------
# Work around a packaging bug in the Streams 6 build: the tuple type model XSD
# is not packaged into streams.operator.internal-*.jar (the pom points at a
# non-existent ../../schema/SPL), so every standalone PE fails at startup with
# exit code 1 and no message. Put the install's own copy of the XSD on the
# PE JVM's boot class path. Only applied when the resource is missing. Only
# affects JVM startup, never the measured tuple path.
# ---------------------------------------------------------------------------
XSD_SHIM=no
setup_xsd_shim() {
    local jar xsd_res="com/ibm/streams/operator/internal/schema/tupleTypeModel.xsd" listing=""
    jar="$(ls "$STREAMS_INSTALL"/system/impl/lib/streams.operator.internal-*.jar 2>/dev/null | head -1)"
    if [ -n "$jar" ]; then
        if [ -x "$JAVA_HOME/bin/jar" ]; then
            listing="$("$JAVA_HOME/bin/jar" tf "$jar" 2>/dev/null)"
        elif command -v unzip >/dev/null 2>&1; then
            listing="$(unzip -Z1 "$jar" 2>/dev/null)"
        fi
        if echo "$listing" | grep -q "$xsd_res"; then
            return 0
        fi
    fi
    local src="$STREAMS_INSTALL/etc/xsd/SPL/tupleTypeModel.xsd"
    [ -f "$src" ] || { log "WARNING: $src missing; cannot apply the XSD shim"; return 0; }
    local shim="$OUT/build/xsd-shim"
    mkdir -p "$shim/$(dirname "$xsd_res")"
    cp "$src" "$shim/$xsd_res"
    export JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Xbootclasspath/a:$shim"
    XSD_SHIM=yes
    log "applied tupleTypeModel.xsd boot class path shim (install lacks it in $(basename "${jar:-operator jar}"))"
}

# ---------------------------------------------------------------------------
# Build
# ---------------------------------------------------------------------------
build_all() {
    local src="$OUT/build/src"
    rm -rf "$src"
    cp -r "$SPL_SRC" "$src"
    local b comps flags c dir
    for b in $SELECTED; do
        comps="$(field "$b" 3)"
        flags="$(field "$b" 4)"
        for c in $(echo "$comps" | tr ',' ' '); do
            dir="$(appdir "$b" "$c")"
            log "build $b: sc -M $c -a $flags $EXTRA_SC_FLAGS"
            rm -rf "$dir"
            if ! (cd "$src" && sc -M "$c" -a $flags $EXTRA_SC_FLAGS -j "$SC_JOBS" \
                    --output-directory="$dir" > "$OUT/logs/build.$b.$(echo "$c" | sed 's/.*:://').log" 2>&1); then
                tail -30 "$OUT/logs/build.$b.$(echo "$c" | sed 's/.*:://').log" >&2
                die "sc failed for $b ($c)"
            fi
            [ -x "$dir/bin/standalone" ] || die "no standalone launcher in $dir/bin"
        done
    done
}

# Record the C++ language level the generated code was compiled with.
probe_cxx_std() {
    local mk
    mk="$(find "$OUT/build" -maxdepth 4 -path "*/build/Makefile" | head -1)"
    if [ -n "$mk" ]; then
        echo "generated_cxx_std=$(grep -o -- '-std=[a-z+0-9]*' "$mk" | sort -u | tr '\n' ' ')" >> "$OUT/env.inner.txt"
    fi
}

# ---------------------------------------------------------------------------
# Run
# ---------------------------------------------------------------------------
PIN=""
[ -n "$CPUS" ] && PIN="taskset -c $CPUS"

# Wait until a TCP port is in LISTEN state (state 0A in /proc/net/tcp*) or
# timeout. /proc/net/tcp6 does not exist on kernels without IPv6, so only
# existing files are read, and awk alone decides (no pipeline under pipefail).
wait_listen() { # wait_listen <port> <timeout-seconds> <pid>
    local hex i files f
    hex="$(printf ':%04X' "$1")"
    files=""
    for f in /proc/net/tcp /proc/net/tcp6; do
        [ -r "$f" ] && files="$files $f"
    done
    for i in $(seq 1 $(( $2 * 10 ))); do
        # shellcheck disable=SC2086
        if awk -v h="$hex" '$4 == "0A" && toupper(substr($2, length($2) - 4)) == h { found = 1 }
                            END { exit !found }' $files; then
            return 0
        fi
        kill -0 "$3" 2>/dev/null || return 1
        sleep 0.1
    done
    return 1
}

RUN_SEQ=0
run_one() { # run_one <bench> <rep>
    local b="$1" rep="$2" mode comps count warmup extra logf rc line
    mode="$(field "$b" 2)"
    comps="$(field "$b" 3)"
    count="$(scaled "$(field "$b" 5)")"
    warmup="$(scaled "$(field "$b" 6)")"
    extra="$(field "$b" 7)"
    logf="$OUT/logs/$b.rep$rep.log"
    RUN_SEQ=$((RUN_SEQ + 1))
    local args="count=$count warmup=$warmup $extra"
    local t0 t1
    t0=$(date +%s)
    if [ "$mode" = single ]; then
        local dir
        dir="$(appdir "$b" "$comps")"
        # shellcheck disable=SC2086
        timeout -k 10 "$RUN_TIMEOUT" $PIN "$dir/bin/standalone" -c $args > "$logf" 2>&1
        rc=$?
    else
        local rdir sdir port rpid spid src
        rdir="$(appdir "$b" "$(echo "$comps" | cut -d, -f1)")"
        sdir="$(appdir "$b" "$(echo "$comps" | cut -d, -f2)")"
        port=$((BASE_PORT + RUN_SEQ % 500))
        # shellcheck disable=SC2086
        timeout -k 10 "$RUN_TIMEOUT" $PIN "$rdir/bin/standalone" -c $args port=$port > "$logf" 2>&1 &
        rpid=$!
        if wait_listen "$port" 120 "$rpid"; then
            # Sender output goes to its own log; the sender has no warmup arg.
            # shellcheck disable=SC2086
            timeout -k 10 "$RUN_TIMEOUT" $PIN "$sdir/bin/standalone" -c count=$count $extra port=$port \
                > "$logf.sender" 2>&1
            src=$?
            wait "$rpid"
            rc=$?
            [ "$rc" = 0 ] && rc=$src
        else
            kill "$rpid" 2>/dev/null
            wait "$rpid" 2>/dev/null
            # Append only after the receiver is gone: it writes at its own offset.
            echo "run.sh: receiver did not listen on port $port" >> "$logf"
            rc=98
        fi
    fi
    t1=$(date +%s)
    line="$(grep -m1 '^{"bench":' "$logf")"
    if [ -n "$line" ] && [ "$rc" = 0 ]; then
        echo "$line" | sed "s/^{/{\"rep\":$rep,\"count\":$count,\"warmup\":$warmup,\"wall_s\":$((t1 - t0)),/" >> "$RAW"
    else
        echo "{\"bench\":\"$b\",\"rep\":$rep,\"count\":$count,\"warmup\":$warmup,\"error\":\"run failed rc=$rc\",\"log\":\"$logf\"}" >> "$RAW"
    fi
    local summary
    summary="$(echo "$line" | sed -n \
        -e 's/.*"tuples_per_sec":\([0-9]*\).*/\1 tuples\/s/p' \
        -e 's/.*"p50_ns":\([0-9]*\).*"p99_ns":\([0-9]*\).*/p50 \1 ns, p99 \2 ns/p')"
    log "rep $rep/$REPS $b: ${summary:-FAILED (rc=$rc, see $logf)}"
}

setup_xsd_shim
probe_env
if [ "$SKIP_BUILD" = 0 ]; then
    build_all
else
    log "skipping build (reusing $OUT/build)"
fi
probe_cxx_std
[ "$BUILD_ONLY" = 1 ] && exit 0

: > "$RAW"
# Round-robin over benchmarks so slow drifts (thermal, background load) are
# spread over all benchmarks instead of hitting one.
for rep in $(seq 1 "$REPS"); do
    for b in $SELECTED; do
        run_one "$b" "$rep"
    done
done
echo "loadavg_inner_end=$(cut -d' ' -f1-3 /proc/loadavg)" >> "$OUT/env.inner.txt"
if grep -q '"error"' "$RAW"; then
    log "some runs failed; see $RAW"
    exit 1
fi
exit 0
