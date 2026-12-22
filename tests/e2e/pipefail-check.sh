#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# The scripts that CI runs under "set -o pipefail" (the end-to-end tests, the
# chart's validation, tools/check-build-options) must not end a pipeline with
# a command that can stop reading before its input ends: head, grep -q, -m or
# -L. When it does, the command before it can get SIGPIPE on its next write,
# and pipefail makes the pipeline fail although the match was found: e2e-kind
# failed so twice (kubectl logs | grep -q, in restart.sh on 6f6f0a5 and in
# kind.sh on 4faa9ec), and "! readelf | grep -q" could pass on a match. Read
# the whole output first (a variable and <<<), or use sed -n 1p.
#
# Usage: tests/e2e/pipefail-check.sh [FILE...]
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"

if [ "$#" -eq 0 ]; then
  set -- tests/e2e/*.sh tests/e2e/lib/*.sh tests/helm/*.sh tools/check-build-options
fi

# A pipe (not ||) into head, or into grep with -q, -m, -L, --quiet or
# --max-count; lines that are comments are not code.
PATTERN='(^|[^|])\|[[:space:]]*(head([[:space:]]|$)|grep[[:space:]]+(-[a-zA-Z]*[qmL][a-zA-Z]*([[:space:]]|$)|--quiet|--silent|--max-count|--files-without-match))'

found=$(grep -nHE "$PATTERN" "$@" | grep -vE '^[^:]+:[0-9]+:[[:space:]]*#' || true)
if [ -n "$found" ]; then
  echo "Pipelines that end in a command that can stop reading early (SIGPIPE under pipefail):"
  echo "$found"
  exit 1
fi
echo "no pipeline ends in head or grep -q/-m/-L in $# files"
