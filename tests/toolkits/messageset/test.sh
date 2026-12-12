#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Test of toolkit message sets: indexes a copy of this toolkit with the
# spl-make-toolkit of an install, which runs spl-make-resource on the
# messageSet of info.xml, and checks what it generates: the C++ header and
# the Perl module of the messages, and the ICU bundle with one resource per
# language, holding the text of that language.
#
# Usage: tests/toolkits/messageset/test.sh   (in the builder image: make messages-test)
#
# Environment:
#   STREAMS_INSTALL  OSStreams install tree (required)
#   OUT              work directory (default <repo>/build/messageset)
#

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../.." && pwd)
: "${STREAMS_INSTALL:?STREAMS_INSTALL must point to an OSStreams install}"
OUT=${OUT:-$ROOT/build/messageset}

log() { printf '=== %s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

rm -rf "$OUT"
mkdir -p "$OUT"
cp -r "$HERE" "$OUT/toolkit"
rm -f "$OUT/toolkit/test.sh"
TK=$OUT/toolkit
NL=$TK/impl/nl

log "Indexing the toolkit"
"$STREAMS_INSTALL/bin/spl-make-toolkit" -i "$TK" 2>&1 | tee "$OUT/index.log" \
  || fail "spl-make-toolkit could not index the toolkit"
for f in include/TestMessages.h include/TestMessages.pm TestMessages.dat; do
  [ -s "$NL/$f" ] || fail "spl-make-resource did not generate impl/nl/$f"
done
grep -q 'define TEST_GREETING(p0)' "$NL/include/TestMessages.h" \
  || fail "TEST_GREETING is not in TestMessages.h"
grep -q '^sub TEST_FAREWELL(\$\$)' "$NL/include/TestMessages.pm" \
  || fail "TEST_FAREWELL is not in TestMessages.pm"

log "Checking the bundle"
mkdir "$OUT/bundle"
icupkg -x '*' -d "$OUT/bundle" "$NL/TestMessages.dat"
# expect LOCALE MESSAGE: the resource of LOCALE holds MESSAGE.
expect() {
  local res=$OUT/bundle/$1.res
  [ -f "$res" ] || fail "no resource $1 in TestMessages.dat"
  # derb opens a bundle by name, relative to its source directory, and
  # exits with 0 even when it cannot: the grep below catches that.
  derb -c -s "$OUT/bundle" "$1.res" > "$OUT/bundle/$1.txt"
  grep -qF -- "$2" "$OUT/bundle/$1.txt" || fail "the resource $1 lacks \"$2\""
}
expect root 'TEST0001I { "Hello, {0}." }'
expect en 'TEST0002E { "Goodbye, {0}: {1}." }'
expect de 'TEST0001I { "Hallo, {0}." }'
expect de 'TEST0002E { "Auf Wiedersehen, {0}: {1}." }'
cat "$OUT/bundle/de.txt"

log "PASS: message set indexed, bundle holds en and de"
