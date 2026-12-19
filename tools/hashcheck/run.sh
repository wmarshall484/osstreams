#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
#
# Checks the hash values and orders that users can observe against the output
# of the Streams 6 (gcc 4.8, std::tr1) runtime, in expected/:
#
#   values.txt         hashCode() of every SPL type, map/set values and order
#   parts.txt          the channel of 40 tuples in five partitionBy regions
#   window-sorted.txt  partitions flushed together by one window marker; their
#                      order is not checked (see docs/modernization/PORT.md)
#
# Usage: tools/hashcheck/run.sh [OUTDIR]   (default: build/hashcheck)
# Needs STREAMS_INSTALL; run it in the builder or runtime image, e.g.
#   make shell CMD='STREAMS_INSTALL=$PWD/build/install/Streams/6.0.0.0 tools/hashcheck/run.sh'
#

set -e

HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(realpath -m "${1:-$HERE/../../build/hashcheck}")
: "${STREAMS_INSTALL:?STREAMS_INSTALL is not set}"

rm -rf "$OUT"
mkdir -p "$OUT/src"
cp -r "$HERE/hashcheck" "$OUT/src/"
cd "$OUT/src"
for m in Values Parts Windows; do
  if ! "$STREAMS_INSTALL/bin/sc" -M "hashcheck::$m" -a -j 2 \
      --output-directory "$OUT/out-$m" --data-directory "$OUT/data" \
      > "$OUT/sc-$m.log" 2>&1; then
    tail -40 "$OUT/sc-$m.log"
    exit 1
  fi
  "$OUT/out-$m/bin/standalone" > "$OUT/run-$m.log" 2>&1
done

cp "$OUT/run-Values.log" "$OUT/values.txt"
grep "^part" "$OUT/run-Parts.log" | sort -V > "$OUT/parts.txt"
grep "^window" "$OUT/run-Windows.log" | LC_ALL=C sort > "$OUT/window-sorted.txt"

rc=0
for f in values parts window-sorted; do
  if cmp -s "$HERE/expected/$f.txt" "$OUT/$f.txt"; then
    echo "$f: same as Streams 6"
  else
    echo "$f: DIFFERS from Streams 6"
    diff "$HERE/expected/$f.txt" "$OUT/$f.txt" | head -20
    rc=1
  fi
done
exit $rc
