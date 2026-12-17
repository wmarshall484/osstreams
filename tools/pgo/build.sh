#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Profile-guided build of the runtime (docs/modernization/BUILDING.md, "Build
# options for speed"):
#
#   1. builds the runtime with instrumentation (CMake PGO=GENERATE), after
#      removing the profiles of an earlier training;
#   2. trains it: compiles benchmark applications with the instrumented sc and
#      runs them (benchmarks/run.sh --image none), which writes the profiles of
#      the runtime libraries to PGO_DIR (default build/objects/pgo);
#   3. rebuilds the runtime with the profiles (PGO=USE) and installs it.
#
# Run it in the builder image, after `make platform`, from the top of the tree:
#
#   make shell CMD='tools/pgo/build.sh'
#   make shell CMD='tools/pgo/build.sh --train fused_pipeline,tcp_hop NPROC=4'
#
# Options:
#   --train LIST   benchmarks to train on (default: fused_pipeline,
#                  threaded_port,windowed_aggregate,tcp_hop)
#   --scale X      tuple counts of the training runs, relative to the
#                  benchmarks' default profile (default 0.2)
#   --reps N       runs per benchmark (default 1)
# Other arguments are passed to both `make runtime` calls (BUILD_TYPE=Release
# is the default, CMAKE_ARGS='...' is extended with the PGO setting).
#
# The profiles name the object files by their absolute path: the PGO=USE build
# must run in the same build directory as the PGO=GENERATE build, as here.
#

set -euo pipefail

DEFAULT_TRAIN=fused_pipeline,threaded_port,windowed_aggregate,tcp_hop
TRAIN=$DEFAULT_TRAIN
SCALE=0.2
REPS=1
MAKE_ARGS=(BUILD_TYPE=Release)
USER_CMAKE_ARGS=""
while [ $# -gt 0 ]; do
  case "$1" in
    --train) TRAIN=$2; shift 2 ;;
    --scale) SCALE=$2; shift 2 ;;
    --reps) REPS=$2; shift 2 ;;
    -h | --help) sed -n '3,/^$/s/^# \{0,1\}//p' "$0"; exit 0 ;;
    CMAKE_ARGS=*) USER_CMAKE_ARGS=${1#CMAKE_ARGS=}; shift ;;
    *=*) MAKE_ARGS+=("$1"); shift ;;
    *) echo "unknown argument: $1" >&2; exit 2 ;;
  esac
done

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
cd "$ROOT"
[ "${DOCKER:-}" = 1 ] || { echo "run this in the builder image: make shell CMD='tools/pgo/build.sh'" >&2; exit 2; }
INSTALL=$(tools/build-info --installdir)
OBJECTS=$(tools/build-info --gendir)/objects
PGO_DIR=$OBJECTS/pgo
case " $USER_CMAKE_ARGS " in
  *-DPGO_DIR=*) PGO_DIR=$(sed -E 's/.*-DPGO_DIR=([^ ]+).*/\1/' <<< "$USER_CMAKE_ARGS") ;;
esac
log() { echo "[pgo] $(date -u +%T) $*"; }

log "1/3: instrumented build (profiles in $PGO_DIR)"
rm -rf "$PGO_DIR"
make runtime "${MAKE_ARGS[@]}" CMAKE_ARGS="$USER_CMAKE_ARGS -DPGO=GENERATE"
rm -rf "$PGO_DIR" # profiles of the compiler runs during the build

log "2/3: training on $TRAIN (scale $SCALE, $REPS runs each)"
OUT=$(tools/build-info --gendir)/pgo-training
rm -rf "$OUT"
benchmarks/run.sh --image none --streams-install "$INSTALL" --install-commit pgo-generate \
  --label pgo-training --out "$OUT" --bench "$TRAIN" --scale "$SCALE" --reps "$REPS" --max-load 1000
n=$(find "$PGO_DIR" -name '*.gcda' | wc -l)
# The processing elements write the profiles of the runtime when they exit.
[ -n "$(find "$PGO_DIR" -name '*PortSignal.cpp.gcda')" ] ||
  { echo "the training wrote no profile of the runtime's port code to $PGO_DIR" >&2; exit 1; }
log "$n profiles written"

log "3/3: optimized build with the profiles"
make runtime "${MAKE_ARGS[@]}" CMAKE_ARGS="$USER_CMAKE_ARGS -DPGO=USE"
log "done: $INSTALL"
