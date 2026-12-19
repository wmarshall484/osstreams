#!/usr/bin/env bash
#
# Copyright 2021 IBM Corporation
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

#
# Run the libFuzzer binaries built by tools/fuzz/build.sh, one target after
# the other, each for a bounded time (see docs/modernization/FUZZING.md).
#
# The checked-in corpus of a target (src/cpp/SPL/TestSrc/Fuzz/corpus/<target>)
# is read only; new inputs go to build/fuzz/corpus/<target>, crashes and other
# failing inputs to build/fuzz/artifacts/<target>/. A target's dictionary
# (<target>.dict) and extra libFuzzer flags (<target>.options, one per line)
# sit next to its harness. The script exits non-zero if any target found a
# failing input.
#
# Environment:
#   FUZZ_TARGETS  targets to run (default: every binary in build/fuzz/bin)
#   FUZZ_TIME     seconds per target (default: 300)
#   FUZZ_JOBS     parallel fuzzing processes per target (default: 1)
#   FUZZ_ARGS     extra libFuzzer arguments
#

set -uo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
FUZZ_DIR=$ROOT/src/cpp/SPL/TestSrc/Fuzz
BIN_DIR=${BIN_DIR:-$ROOT/build/fuzz/bin}
WORK_DIR=${WORK_DIR:-$ROOT/build/fuzz}
FUZZ_TIME=${FUZZ_TIME:-300}
FUZZ_JOBS=${FUZZ_JOBS:-1}
FUZZ_ARGS=${FUZZ_ARGS:-}

if [ -z "${FUZZ_TARGETS:-}" ]; then
  FUZZ_TARGETS=$(cd "$BIN_DIR" 2>/dev/null && find . -maxdepth 1 -type f -name '*-fuzzer' -printf '%f\n' | sort)
fi
if [ -z "$FUZZ_TARGETS" ]; then
  echo "no fuzz targets in $BIN_DIR: run tools/fuzz/build.sh first (make fuzz-build)" >&2
  exit 1
fi

# Leaks are reported separately: the parsers keep per-thread state on
# purpose (FUZZING.md). Every other report stops the target. An allocation
# that cannot be made throws std::bad_alloc, as without ASan.
export ASAN_OPTIONS=${ASAN_OPTIONS:-detect_leaks=0:abort_on_error=1:symbolize=1:allocator_may_return_null=1}
export UBSAN_OPTIONS=${UBSAN_OPTIONS:-print_stacktrace=1:halt_on_error=1:suppressions=$FUZZ_DIR/ubsan.supp}
# Some runtime messages are looked up in the install tree.
if [ -z "${STREAMS_INSTALL:-}" ]; then
  STREAMS_INSTALL=$("$ROOT/tools/build-info" --installdir 2>/dev/null || true)
  export STREAMS_INSTALL
fi

status=0
for target in $FUZZ_TARGETS; do
  bin=$BIN_DIR/$target
  if [ ! -x "$bin" ]; then
    echo "$target: $bin not built" >&2
    status=1
    continue
  fi
  corpus=$WORK_DIR/corpus/$target
  artifacts=$WORK_DIR/artifacts/$target
  mkdir -p "$corpus" "$artifacts"
  args=(-max_total_time="$FUZZ_TIME" -timeout=10 -rss_limit_mb=2048 -max_len=4096
        -print_final_stats=1 -artifact_prefix="$artifacts/")
  if [ -f "$FUZZ_DIR/$target.dict" ]; then
    args+=(-dict="$FUZZ_DIR/$target.dict")
  fi
  # Target-specific libFuzzer flags, one per line.
  if [ -f "$FUZZ_DIR/$target.options" ]; then
    while read -r option; do
      case $option in
        ''|'#'*) ;;
        *) args+=("$option") ;;
      esac
    done < "$FUZZ_DIR/$target.options"
  fi
  if [[ " ${args[*]} " == *" -fork="* ]]; then
    # Fork mode: libFuzzer restarts its worker processes; run FUZZ_JOBS.
    args+=(-fork="$FUZZ_JOBS")
  elif [ "$FUZZ_JOBS" -gt 1 ]; then
    args+=(-jobs="$FUZZ_JOBS" -workers="$FUZZ_JOBS")
  fi
  echo "== $target: ${FUZZ_TIME}s, $FUZZ_JOBS job(s)"
  stamp=$artifacts/.started
  touch "$stamp"
  # shellcheck disable=SC2086
  (cd "$artifacts" && "$bin" "${args[@]}" $FUZZ_ARGS "$corpus" "$FUZZ_DIR/corpus/$target")
  rc=$?
  # Failing inputs of this run (with -jobs, libFuzzer's own exit status
  # does not reflect its workers').
  found=$(find "$artifacts" -maxdepth 1 -newer "$stamp" \
            \( -name 'crash-*' -o -name 'oom-*' -o -name 'timeout-*' -o -name 'leak-*' \) | sort)
  if [ $rc -ne 0 ] || [ -n "$found" ]; then
    echo "$target: failing inputs (exit $rc):" >&2
    for f in $found; do
      echo "  $f" >&2
    done
    status=1
  fi
done
exit $status
