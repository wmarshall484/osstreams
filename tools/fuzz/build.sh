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
# Build the libFuzzer binaries of the fuzz targets in
# src/cpp/SPL/TestSrc/Fuzz with clang (see docs/modernization/FUZZING.md).
#
# Runs in the streams-fuzz image (`make fuzz-build` does that), after a regular
# gcc build of the runtime in build/objects (`make runtime`, or at least
# `make -C src -f Makefile dstconfig configure all`). Each target is the
# harness plus the runtime sources it is about, compiled with
# -fsanitize=fuzzer and the sanitizers; it links against the regular,
# uninstrumented libraries of that build for everything else. The compiler
# include paths, definitions and libraries are taken from the build's
# build.ninja, from the replay executable of the same target.
#
# Environment:
#   FUZZ_TARGETS     targets to build (default: all of them)
#   FUZZ_SANITIZERS  sanitizers besides fuzzer (default: address,undefined)
#   CXX, CC          clang (default: clang++-18, clang-18)
#   OBJ_DIR          gcc build tree (default: build/objects)
#   OUT_DIR          output directory (default: build/fuzz/bin)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
SRC=$ROOT/src/cpp
OBJ_DIR=${OBJ_DIR:-$ROOT/build/objects}
OUT_DIR=${OUT_DIR:-$ROOT/build/fuzz/bin}
CXX=${CXX:-clang++-18}
CC=${CC:-clang-18}
FUZZ_SANITIZERS=${FUZZ_SANITIZERS:-address,undefined}

# The sources compiled into each target, with coverage and sanitizer
# instrumentation: paths under src/cpp, or under the build tree's cpp
# directory for generated sources (prefix "@"). Header-only code
# (collections, buffers) is instrumented through the harness itself.
declare -A TARGET_SOURCES=(
  [filter-expression-fuzzer]="
    SPL/Runtime/Operator/Port/FilterExpression.cpp
    SPL/Runtime/Operator/Port/FilterEvaluator.cpp
    SPL/Runtime/Type/String.cpp"
  [subscription-expression-fuzzer]="
    SPL/Runtime/Operator/Port/SubscriptionExpression.cpp
    SPL/Runtime/Operator/Port/SubsExpressionEvaluator.cpp
    SPL/Runtime/Type/String.cpp"
  [tuple-deserialization-fuzzer]="
    SPL/Runtime/Serialization/StreamByteBuffer.cpp
    SPL/Runtime/Serialization/NativeByteBuffer.cpp
    SPL/Runtime/Serialization/NetworkByteBuffer.cpp
    SPL/Runtime/Type/Blob.cpp
    SPL/Runtime/Type/Decimal.cpp
    SPL/Runtime/Type/Optional.cpp
    SPL/Runtime/Type/String.cpp
    SPL/Runtime/Type/Timestamp.cpp"
  [spl-parser-fuzzer]="
    SPL/FrontEnd/TreeHelper.cpp
    SPL/FrontEnd/AstNode.cpp
    SPL/FrontEnd/ParserContexts.cpp
    @SPL/FrontEnd/SPLLexer.cpp
    @SPL/FrontEnd/SPLParser.cpp"
)
# The harness of each target.
declare -A TARGET_HARNESS=(
  [filter-expression-fuzzer]=FilterExpressionFuzzer.cpp
  [subscription-expression-fuzzer]=SubscriptionExpressionFuzzer.cpp
  [tuple-deserialization-fuzzer]=TupleDeserializationFuzzer.cpp
  [spl-parser-fuzzer]=SPLParserFuzzer.cpp
)

TARGETS=${FUZZ_TARGETS:-${!TARGET_HARNESS[*]}}

NINJA_FILE=$OBJ_DIR/build.ninja
if [ ! -f "$NINJA_FILE" ]; then
  echo "$NINJA_FILE not found: build the runtime first (make runtime)" >&2
  exit 1
fi

# Print the value of variable $2 of the first ninja build statement whose
# outputs match the extended regular expression $1.
ninja_var() {
  awk -v target="$1" -v var="$2" '
    /^build / { inside = ($0 ~ target) ; next }
    inside && $1 == var && $2 == "=" { sub(/^[ \t]*[A-Z_]+ = /, ""); print; exit }
    !/^  / { inside = 0 }
  ' "$NINJA_FILE"
}

mkdir -p "$OUT_DIR"
for target in $TARGETS; do
  harness=${TARGET_HARNESS[$target]:-}
  if [ -z "$harness" ]; then
    echo "unknown fuzz target: $target" >&2
    exit 1
  fi
  # The replay executable of this target: its object and link statements.
  obj_re="^build cpp/SPL/TestSrc/Fuzz/CMakeFiles/$target\\.dir/${harness//./\\.}\\.o:"
  exe_re="^build cpp/SPL/TestSrc/Fuzz/$target:"
  defines=$(ninja_var "$obj_re" DEFINES)
  includes=$(ninja_var "$obj_re" INCLUDES)
  libs=$(ninja_var "$exe_re" LINK_LIBRARIES)
  link_flags=$(ninja_var "$exe_re" LINK_FLAGS)
  if [ -z "$includes" ] || [ -z "$libs" ]; then
    echo "$target: not configured in $NINJA_FILE (re-run cmake: make -C src -f Makefile configure)" >&2
    exit 1
  fi
  # Library paths in LINK_LIBRARIES are relative to the build tree (which
  # LINK_LIBRARIES also names as the run path).
  libs=$(cd "$OBJ_DIR" && for l in $libs; do
           case $l in
             -*|/*) printf '%s ' "$l" ;;
             *) printf '%s ' "$OBJ_DIR/$l" ;;
           esac
         done)

  flags="-std=gnu++17 -g -O1 -fno-omit-frame-pointer -fsanitize=fuzzer,$FUZZ_SANITIZERS"
  if [[ $FUZZ_SANITIZERS == *undefined* ]]; then
    # As in the gcc sanitizer build (docs/modernization/SANITIZERS.md); and
    # every report must stop the fuzzer. Reports of a check that can recover
    # stop it too (UBSAN_OPTIONS=halt_on_error=1 in run.sh), and only those
    # can be suppressed (src/cpp/SPL/TestSrc/Fuzz/ubsan.supp).
    flags="$flags -fno-sanitize=vptr -fno-sanitize-recover=all"
    flags="$flags -fsanitize-recover=signed-integer-overflow"
  fi
  sources="$SRC/SPL/TestSrc/Fuzz/$harness"
  for s in ${TARGET_SOURCES[$target]}; do
    case $s in
      @*) sources="$sources $OBJ_DIR/cpp/${s#@}" ;;
      *) sources="$sources $SRC/$s" ;;
    esac
  done

  echo "== $target"
  objdir=$OUT_DIR/obj/$target
  mkdir -p "$objdir"
  objects=
  for s in $sources; do
    o=$objdir/$(basename "$s").o
    # Warnings are the regular (gcc, -Werror) build's business.
    # shellcheck disable=SC2086
    "$CXX" $flags $defines $includes -w -c "$s" -o "$o"
    objects="$objects $o"
  done
  # Export the instrumented definitions so that calls from the uninstrumented
  # runtime library reach them too.
  # shellcheck disable=SC2086
  "$CXX" $flags $link_flags -rdynamic $objects -o "$OUT_DIR/$target" $libs
done
echo "fuzz targets in $OUT_DIR"
