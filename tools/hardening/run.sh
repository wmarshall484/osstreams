#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Checks the hardening of an install and of an application compiled with it
# (docs/modernization/HARDENING.md): compiles app/hardening::Main with sc -a,
# checks that sc passed the flags of the level, runs the application
# standalone, checks its output, then runs check-elf --require=LEVEL over the
# install's ELF files and the application's.
#
# Usage: tools/hardening/run.sh [--level on|full] [OUTDIR]
#   --level   the HARDENING level the install was built with (default: on)
#   OUTDIR    default: build/hardening
# Needs STREAMS_INSTALL; run it in the builder or runtime image, e.g.
#   make shell CMD='STREAMS_INSTALL=$(tools/build-info --installdir) tools/hardening/run.sh'
#

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
LEVEL=on
if [ "${1:-}" = --level ]; then
  LEVEL=$(tr '[:upper:]' '[:lower:]' <<< "${2:?--level needs on or full}")
  shift 2
fi
case "$LEVEL" in
  on) FLAGS_WANTED="-D_FORTIFY_SOURCE=3 -fno-stack-protector -fno-stack-clash-protection -fcf-protection=none" ;;
  full) FLAGS_WANTED="-D_FORTIFY_SOURCE=3 -fstack-protector-strong -fstack-clash-protection -fcf-protection=full" ;;
  *) echo "unknown level: $LEVEL (on or full)" >&2; exit 2 ;;
esac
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
CPP_OPTIONS=$(cat "$OUT/app/build/cppOptions")
LD_OPTIONS=$(cat "$OUT/app/build/ldOptions")
echo "Compile flags: $CPP_OPTIONS"
echo "Link flags:$LD_OPTIONS"
for flag in $FLAGS_WANTED; do
  grep -qe "$flag" <<< " $CPP_OPTIONS " || { echo "FAIL: sc did not pass $flag (level $LEVEL)" >&2; exit 1; }
done
for flag in -Wl,-z,relro -Wl,-z,now -Wl,-z,noexecstack; do
  grep -qe "$flag" <<< "$LD_OPTIONS" || { echo "FAIL: sc did not pass $flag" >&2; exit 1; }
done
echo "sc passed the flags of hardening level $LEVEL"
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

"$HERE/check-elf" --require="$LEVEL" "$STREAMS_INSTALL" "$OUT/app/bin"
