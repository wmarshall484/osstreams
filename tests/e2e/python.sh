#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of a Python application on Kubernetes: compiles
# contrib/streamsx.topology/samples/pipeline.py (endless source) into a
# bundle in the builder image, then runs tests/e2e/kind.sh with it: kind
# cluster, Helm chart, job in two processing elements whose Python operators
# must run and pass tuples to each other.
#
# Usage: tests/e2e/python.sh
#
# Needs what kind.sh needs, a runtime image with Python
# (make runtime-image-build) and, unless SAB is given, the install tree with
# the toolkit (make platform runtime python-toolkit) and the builder image.
#
# Environment: as kind.sh (RUNTIME_IMAGE, SAB, CLUSTER, KIND_NODE_IMAGE,
# NAMESPACE, POD_SECURITY, ARTIFACTS (default build/e2e/python), KEEP,
# TIMEOUT, MIN_TUPLES).
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
SAB_NAME=osstreams.sample.Pipeline.sab

log() { printf '\n=== [%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { printf '\nFAIL: %s\n' "$*" >&2; exit 1; }

if [ -z "${SAB:-}" ]; then
  install=$(find "$ROOT/build/install/Streams" -mindepth 1 -maxdepth 1 -type d 2> /dev/null | head -n 1)
  [ -n "$install" ] || fail "no install tree in build/install; run make platform runtime python-toolkit, or set SAB"
  toolkit=$install/toolkits/com.ibm.streamsx.topology
  [ -f "$toolkit/toolkit.xml" ] || fail "no toolkit in $toolkit; run make python-toolkit, or set SAB"
  out=$ROOT/build/e2e/python-app
  log "Compiling samples/pipeline.py (install tree $install)"
  rm -rf "$out"
  mkdir -p "$out"
  # Under the source tree: the builder container only sees that.
  make -C "$ROOT" --no-print-directory shell CMD="set -e; cd $out; \
    STREAMS_INSTALL=$install PYTHONPATH=$toolkit/opt/python/packages \
    python3 $ROOT/contrib/streamsx.topology/samples/pipeline.py --count 0 --period 0.1 \
      > $out/compile.log 2>&1 || { tail -n 50 $out/compile.log; exit 1; }"
  SAB=$out/$SAB_NAME
  [ -f "$SAB" ] || fail "no bundle $SAB"
fi

export SAB SAB_NAME
export JOB=python
export JOB_MANIFEST=$ROOT/tests/e2e/manifests/python-job.yaml
export SINK_PATTERN='^PYTHON received n=[0-9]+ square=[0-9]+$'
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/python}
export CLUSTER=${CLUSTER:-osstreams-e2e-python}
exec "$ROOT/tests/e2e/kind.sh"
