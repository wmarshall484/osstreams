#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Standalone test of the Python application API: compiles
# samples/pipeline.py into a bundle with the toolkit of the install tree,
# runs the bundle standalone (java -jar) and checks what its sink prints.
#
# Usage: tests/standalone.sh   (in the builder image: make python-test)
#
# Needs the toolkit built into the install (build.sh, make python-toolkit),
# Python 3.12 with its headers and dill, and a JDK 17.
#
# Environment:
#   STREAMS_INSTALL  OSStreams install tree with the toolkit (required)
#   OUT              work directory (default <repo>/build/python/standalone)
#   TIMEOUT          seconds the bundle may run (default 300)
#

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
SRC=$(dirname "$HERE")
ROOT=$(cd "$SRC/../.." && pwd)
: "${STREAMS_INSTALL:?STREAMS_INSTALL must point to an OSStreams install}"
OUT=${OUT:-$ROOT/build/python/standalone}
TIMEOUT=${TIMEOUT:-300}
TOOLKIT=$STREAMS_INSTALL/toolkits/com.ibm.streamsx.topology
COUNT=20

log() { printf '=== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

[ -f "$TOOLKIT/toolkit.xml" ] || fail "no toolkit in $TOOLKIT: run build.sh (make python-toolkit)"

rm -rf "$OUT"
mkdir -p "$OUT"
cd "$OUT"

log "Compiling samples/pipeline.py (python3 $(python3 -c 'import platform; print(platform.python_version())'))"
PYTHONPATH=$TOOLKIT/opt/python/packages \
  python3 "$SRC/samples/pipeline.py" --count "$COUNT" --context BUNDLE 2>&1 | tee compile.log
SAB=$OUT/osstreams.sample.Pipeline.sab
[ -f "$SAB" ] || fail "no bundle $SAB"

log "Running $(basename "$SAB") standalone"
rc=0
timeout "$TIMEOUT" java -jar "$SAB" > run.log 2>&1 || rc=$?
cat run.log
[ "$rc" -eq 0 ] || fail "the standalone application exited with $rc"

expected=$OUT/expected.txt
for ((n = 0; n < COUNT; n += 2)); do
  echo "PYTHON received n=$n square=$((n * n))"
done > "$expected"
grep '^PYTHON received' run.log > "$OUT/received.txt" || true
diff -u "$expected" "$OUT/received.txt" || fail "the sink did not print the expected tuples"
log "PASS: $(wc -l < "$expected") tuples as expected"
