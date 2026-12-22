#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of the threading models (threading/Main.spl): compiles each application
# with the install's sc and runs it standalone. The source sends bursts of 1 to 400 tuples
# with idle gaps of 0.2, 2 and 20 ms; the sink checks that every tuple arrives exactly once,
# in order, with the value the Functor computed, and reports how long the first tuple of
# each burst took to arrive.
#
#   dynamic       @threading(model=dynamic, threads=3, elastic=false): scheduled ports
#   threadedport  threaded ports (SPL::ActiveQueue) in front of two operators
#   elastic       @threading(model=dynamic, elastic=true), about 25 s: the runtime adapts
#                 the thread count and switches queues on and off every 10 s
#
# The scheduler threads of the dynamic model sleep when they find no work; a producer wakes
# one when it adds work. Without that wakeup, the first tuple after a gap waits until a thread
# polls again (up to 100 ms), so the test also fails when the 90th percentile of the
# first tuples' latency exceeds MAX_P90_US in the dynamic model.
#
# Usage: tests/runtime/threading/test.sh [APP...]   (in the builder image: make threading-test)
#
# Environment:
#   STREAMS_INSTALL  OSStreams install tree (required)
#   OUT              work directory (default <repo>/build/threading-test)
#   LOOP             run each application this many times (default 1)
#   MAX_P90_US       limit for the 90th percentile of the first-tuple latency, dynamic
#                    model (default 10000)
#   TIMEOUT          seconds one run may take (default 300)
#

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../.." && pwd)
: "${STREAMS_INSTALL:?STREAMS_INSTALL must point to an OSStreams install}"
OUT=${OUT:-$ROOT/build/threading-test}
LOOP=${LOOP:-1}
MAX_P90_US=${MAX_P90_US:-10000}
TIMEOUT=${TIMEOUT:-300}
APPS=("$@")
[ ${#APPS[@]} -gt 0 ] || APPS=(dynamic threadedport elastic)

log() { printf '=== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

main_of() {
  case $1 in
    dynamic) echo threading::Dynamic ;;
    threadedport) echo threading::ThreadedPort ;;
    elastic) echo threading::DynamicElastic ;;
    *) fail "unknown application $1" ;;
  esac
}

mkdir -p "$OUT"
# sc writes toolkit.xml into the application directory: compile a copy.
rm -rf "$OUT/src"
mkdir "$OUT/src"
cp -r "$HERE/threading" "$OUT/src/"
for app in "${APPS[@]}"; do
  main=$(main_of "$app")
  if [ ! -x "$OUT/$app/bin/standalone" ]; then
    log "Compiling $main"
    (cd "$OUT/src" && "$STREAMS_INSTALL/bin/sc" -M "$main" -a --output-directory "$OUT/$app" \
      --data-directory "$OUT/data") > "$OUT/$app.sc.log" 2>&1 \
      || { cat "$OUT/$app.sc.log"; fail "sc could not compile $main"; }
  fi
done

failures=0
for i in $(seq 1 "$LOOP"); do
  for app in "${APPS[@]}"; do
    logf=$OUT/$app.run.log
    rc=0
    timeout -k 10 "$TIMEOUT" "$OUT/$app/bin/standalone" > "$logf" 2>&1 || rc=$?
    line=$(grep '^THREADING-TEST ' "$logf" || true)
    printf '%s run %d: %s\n' "$app" "$i" "${line:-no result (exit $rc)}"
    ok=1
    if [ "$rc" -ne 0 ] || [ -z "$line" ]; then
      ok=0
    else
      val() { sed -E "s/.* $1=(-?[0-9]+).*/\1/" <<< "$line"; }
      [ "$(val received)" = "$(val expected)" ] || ok=0
      [ "$(val outOfOrder)" = 0 ] && [ "$(val wrong)" = 0 ] || ok=0
      if [ "$app" != threadedport ] && [ "$(val p90)" -gt "$MAX_P90_US" ]; then
        printf '%s: the 90th percentile of the first-tuple latency exceeds %d us\n' "$app" "$MAX_P90_US"
        ok=0
      fi
    fi
    if [ $ok -eq 0 ]; then
      failures=$((failures + 1))
      cp "$logf" "$OUT/$app.failed-$i.log"
      tail -20 "$logf"
    fi
  done
done

[ $failures -eq 0 ] || fail "$failures failed run(s); logs in $OUT"
log "All runs passed"
