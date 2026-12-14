#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Tuple types end to end (tuples/Main.spl): compiles the application with the install's sc,
# once with typed tuples and once with facade tuples (sc -k), runs each standalone and
# compares what it prints, sorted, with expected.txt. It covers the code generation of tuple
# classes and of the standard operators that build, copy and keep tuples, and the string and
# list types they use.
#
# Usage: tests/runtime/tuples/test.sh   (in the builder image: make tuples-test)
#
# Environment:
#   STREAMS_INSTALL  OSStreams install tree (required)
#   OUT              work directory (default <repo>/build/tuples-test)
#   TIMEOUT          seconds one run may take (default 300)
#

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../.." && pwd)
: "${STREAMS_INSTALL:?STREAMS_INSTALL must point to an OSStreams install}"
OUT=${OUT:-$ROOT/build/tuples-test}
TIMEOUT=${TIMEOUT:-300}

log() { printf '=== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

mkdir -p "$OUT"
# sc writes toolkit.xml into the application directory: compile a copy.
rm -rf "$OUT/src"
mkdir "$OUT/src"
cp -r "$HERE/tuples" "$OUT/src/"

failures=0
for variant in typed facade; do
  flags=()
  [ "$variant" = facade ] && flags=(-k)
  log "Compiling tuples::Main ($variant tuples)"
  rm -rf "$OUT/$variant"
  (cd "$OUT/src" && "$STREAMS_INSTALL/bin/sc" -M tuples::Main -a "${flags[@]}" \
    --output-directory "$OUT/$variant" --data-directory "$OUT/data") > "$OUT/$variant.sc.log" 2>&1 \
    || { cat "$OUT/$variant.sc.log"; fail "sc could not compile tuples::Main ($variant)"; }
  rc=0
  timeout -k 10 "$TIMEOUT" "$OUT/$variant/bin/standalone" > "$OUT/$variant.out" 2> "$OUT/$variant.err" || rc=$?
  grep -v '^Picked up ' "$OUT/$variant.out" | LC_ALL=C sort > "$OUT/$variant.sorted" || true
  if [ "$rc" -ne 0 ]; then
    tail -20 "$OUT/$variant.err"
    printf '%s: exit %d\n' "$variant" "$rc"
    failures=$((failures + 1))
  elif ! diff -u "$HERE/expected.txt" "$OUT/$variant.sorted" > "$OUT/$variant.diff"; then
    head -40 "$OUT/$variant.diff"
    printf '%s: output differs from expected.txt (%s)\n' "$variant" "$OUT/$variant.diff"
    failures=$((failures + 1))
  else
    printf '%s: %d lines as expected\n' "$variant" "$(wc -l < "$OUT/$variant.sorted")"
  fi
done

[ $failures -eq 0 ] || fail "$failures variant(s) failed; logs in $OUT"
log "All variants passed"
