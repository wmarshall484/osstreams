#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Checks the hardening of an install and of an application compiled with it
# (docs/modernization/HARDENING.md): compiles app/hardening::Main with sc -a,
# runs it standalone, checks its output, then runs check-elf --require over
# the install's ELF files and the application's.
#
# Usage: tools/hardening/run.sh [OUTDIR]   (default: build/hardening)
# Needs STREAMS_INSTALL; run it in the builder or runtime image, e.g.
#   make shell CMD='STREAMS_INSTALL=$(tools/build-info --installdir) tools/hardening/run.sh'
#

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
OUT=$(realpath -m "${1:-$HERE/../../build/hardening}")
: "${STREAMS_INSTALL:?STREAMS_INSTALL is not set}"
EXPECTED="hardening: 500 tuples, sum 254445"

rm -rf "$OUT"
mkdir -p "$OUT/src"
cp -r "$HERE/app/hardening" "$OUT/src/"
cd "$OUT/src"
if ! "$STREAMS_INSTALL/bin/sc" -M hardening::Main -a -j 2 --output-directory "$OUT/app" \
    --data-directory "$OUT/data" > "$OUT/sc.log" 2>&1; then
  tail -40 "$OUT/sc.log"
  echo "FAIL: sc could not compile the application" >&2
  exit 1
fi
echo "Compile flags: $(cat "$OUT/app/build/cppOptions")"
echo "Link flags:$(cat "$OUT/app/build/ldOptions")"
"$OUT/app/bin/standalone" > "$OUT/run.log" 2>&1 || {
  cat "$OUT/run.log"
  echo "FAIL: the application exited with an error" >&2
  exit 1
}
if ! grep -qx "$EXPECTED" "$OUT/run.log"; then
  cat "$OUT/run.log"
  echo "FAIL: expected \"$EXPECTED\"" >&2
  exit 1
fi
echo "Application output as expected: $EXPECTED"

"$HERE/check-elf" --require "$STREAMS_INSTALL" "$OUT/app/bin"
