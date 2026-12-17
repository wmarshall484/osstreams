#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# The JVM in sc, spl-make-toolkit and the PE, with each heap allocator (javatest/javatest/Main.spl):
# compiles the application, whose toolkit has an annotated Java primitive operator and Java
# functions, with the install's sc, once with typed tuples and once with facade tuples (sc -k),
# and runs each standalone with STREAMS_ALLOCATOR=glibc and =mimalloc; the output, sorted, must
# be expected.txt, and the PE must report the allocator it was asked for. sc compiles the facade
# variant under mimalloc (preloaded), so that spl-make-toolkit's and sc's JVMs run on it too.
# The mimalloc runs are skipped, with a notice, where libmimalloc is not installed or the runtime
# is a sanitizer build (system/impl/bin/streams-allocator refuses it).
#
# Usage: tests/runtime/java/test.sh   (in the builder image: make java-test)
#
# Environment:
#   STREAMS_INSTALL  OSStreams install tree (required)
#   OUT              work directory (default <repo>/build/java-test)
#   ALLOCATORS       allocators to run with (default "glibc mimalloc")
#   TIMEOUT          seconds one run may take (default 300)
#

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../.." && pwd)
: "${STREAMS_INSTALL:?STREAMS_INSTALL must point to an OSStreams install}"
OUT=${OUT:-$ROOT/build/java-test}
ALLOCATORS=${ALLOCATORS:-glibc mimalloc}
TIMEOUT=${TIMEOUT:-300}
: "${JAVA_HOME:=$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
export JAVA_HOME

log() { printf '=== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

# The library that STREAMS_ALLOCATOR=$1 preloads ("" for glibc); fails if it cannot be used.
preload_of() { STREAMS_ALLOCATOR=$1 "$STREAMS_INSTALL/system/impl/bin/streams-allocator" 2>&1; }
usable=()
for a in $ALLOCATORS; do
  if lib=$(preload_of "$a"); then
    usable+=("$a")
    [ -n "$lib" ] && MIMALLOC_LIB=$lib
  else
    printf 'SKIP %s: %s\n' "$a" "$lib"
  fi
done
[ ${#usable[@]} -gt 0 ] || fail "no allocator to test with"

mkdir -p "$OUT"
# sc writes toolkit.xml and the models of the Java operator and functions into the
# application directory: compile a copy. The Java classes go to impl/java/bin, where
# spl-make-toolkit looks for annotated classes.
rm -rf "$OUT/src"
cp -r "$HERE/javatest" "$OUT/src"
log "Compiling the Java classes"
mkdir -p "$OUT/src/impl/java/bin"
"$JAVA_HOME/bin/javac" --release 17 -d "$OUT/src/impl/java/bin" \
  -cp "$STREAMS_INSTALL/lib/com.ibm.streams.operator.jar" \
  "$OUT/src/impl/java/src/javatest/"*.java

failures=0
for variant in typed facade; do
  flags=()
  [ "$variant" = facade ] && flags=(-k)
  # sc and spl-make-toolkit under mimalloc for the facade variant, when it can be used.
  sc_env=()
  if [ "$variant" = facade ] && [ -n "${MIMALLOC_LIB:-}" ]; then
    sc_env=(LD_PRELOAD="$MIMALLOC_LIB${LD_PRELOAD:+:$LD_PRELOAD}")
  fi
  log "Compiling javatest::Main ($variant tuples${sc_env:+, sc under mimalloc})"
  rm -rf "$OUT/$variant" "$OUT/src/toolkit.xml"
  (cd "$OUT/src" && env "${sc_env[@]}" "$STREAMS_INSTALL/bin/sc" -M javatest::Main -a "${flags[@]}" \
    --output-directory "$OUT/$variant" --data-directory "$OUT/data") > "$OUT/$variant.sc.log" 2>&1 \
    || { tail -40 "$OUT/$variant.sc.log"; fail "sc could not compile javatest::Main ($variant)"; }
  for a in "${usable[@]}"; do
    name=$variant.$a
    rc=0
    STREAMS_ALLOCATOR=$a timeout -k 10 "$TIMEOUT" "$OUT/$variant/bin/standalone" \
      > "$OUT/$name.out" 2> "$OUT/$name.err" || rc=$?
    grep -v '^Picked up \|^allocator ' "$OUT/$name.out" | LC_ALL=C sort > "$OUT/$name.sorted" || true
    got=$(sed -n 's/^allocator //p' "$OUT/$name.out")
    if [ "$rc" -ne 0 ]; then
      tail -20 "$OUT/$name.err"
      printf '%s: exit %d\n' "$name" "$rc"
      failures=$((failures + 1))
    elif [ "$got" != "$a" ]; then
      printf '%s: the PE ran on %s\n' "$name" "${got:-an unknown allocator}"
      failures=$((failures + 1))
    elif ! diff -u "$HERE/expected.txt" "$OUT/$name.sorted" > "$OUT/$name.diff"; then
      head -40 "$OUT/$name.diff"
      printf '%s: output differs from expected.txt (%s)\n' "$name" "$OUT/$name.diff"
      failures=$((failures + 1))
    else
      printf '%s: %d lines as expected, allocator %s\n' "$name" "$(wc -l < "$OUT/$name.sorted")" "$got"
    fi
  done
done

[ $failures -eq 0 ] || fail "$failures run(s) failed; logs in $OUT"
log "All runs passed"
