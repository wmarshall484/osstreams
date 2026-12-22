#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of placement in tagged host pools on Kubernetes. In the SPL
# application tests/e2e/placement the Beacon runs in a host pool whose tags
# are ib and blue, which are conjunctive: its PE may only run on a node that
# carries both. Submitted with legacy fusion, the Beacon and the sink run in
# two PE pods:
#
#  1. with no tag on the node, the Beacon's pod is unschedulable, and its node
#     affinity names both tags;
#  2. with the label tags.streams.ibm.com/ib on the node, it still is: one tag
#     of two is not enough;
#  3. with the label streams.ibm.com/hostpool=blue (the form earlier
#     controllers understood) added, it runs on that node and the sink prints
#     the Beacon's tuples.
#
# The job is Submitted as soon as its pods exist, whether they can be
# scheduled or not.
#
# Usage: tests/e2e/placement.sh
#
# Needs what kind.sh needs.
#
# Environment: as kind.sh (RUNTIME_IMAGE, SAB, CLUSTER (default
# osstreams-e2e-placement), KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY,
# ARTIFACTS (default build/e2e/placement), KEEP, TIMEOUT, MIN_TUPLES), and
#   SETTLE  seconds the scheduler gets to place the pod after a node label
#           that must not let it (default 15)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export APP_DIR=$ROOT/tests/e2e/placement
export MAIN_COMPOSITE=e2e.placement::Main
export APP_OUT=$ROOT/build/e2e/placement-app
export JOB=placement
export JOB_MANIFEST=$ROOT/tests/e2e/manifests/placement-job.yaml
export SAB_NAME=e2e.placement.Main.sab
export SINK_PATTERN='^PLACEMENT received seq=[0-9]+$'
export CLUSTER=${CLUSTER:-osstreams-e2e-placement}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/placement}
SETTLE=${SETTLE:-15}

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

NODE=$CLUSTER-control-plane
NODE_LABELS=(tags.streams.ibm.com/ib tags.streams.ibm.com/blue streams.ibm.com/hostpool)

unlabel_node() {
  local key
  for key in "${NODE_LABELS[@]}"; do
    k label node "$NODE" "$key-" > /dev/null 2>&1 || true
  done
}

# Exactly $1 PE pods, in any phase.
pe_pods() {
  [ "$(kn get pods -l "$PE_SELECTOR" -o name | wc -l)" -eq "$1" ]
}

# The PE pod with a node affinity: the Beacon's.
tagged_pod() {
  kn get pods -l "$PE_SELECTOR" \
    -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.spec.affinity.nodeAffinity}{"\n"}{end}' \
    | awk 'NF > 1 { print $1 }'
}

unschedulable() {
  local pod
  pod=$(tagged_pod)
  [ -n "$pod" ] || return 1
  [ "$(kn get pod "$pod" \
    -o jsonpath='{.status.conditions[?(@.type=="PodScheduled")].reason}')" = Unschedulable ]
}

run_placement_job() {
  log "Removing the tag labels from node $NODE"
  unlabel_node
  k get node "$NODE" --show-labels

  log "Submitting job $JOB"
  kn apply -f "$JOB_MANIFEST"
  wait_for "2 PE pods" "$TIMEOUT" pe_pods 2
  [ "$(tagged_pod | wc -l)" -eq 1 ] || fail "expected one PE pod with a node affinity, found: $(tagged_pod)"

  log "No tag on the node: the Beacon's pod must be unschedulable"
  wait_for "the Beacon's pod to be unschedulable" "$TIMEOUT" unschedulable
  local pod affinity
  pod=$(tagged_pod)
  affinity=$(kn get pod "$pod" -o jsonpath='{.spec.affinity.nodeAffinity}')
  mkdir -p "$ARTIFACTS"
  echo "$affinity" > "$ARTIFACTS/node-affinity.json"
  echo "$affinity"
  for key in tags.streams.ibm.com/ib tags.streams.ibm.com/blue; do
    grep -q "\"$key\"" <<< "$affinity" || fail "the node affinity of $pod does not name $key"
  done
  # The job is Submitted once its pods exist, scheduled or not; the sink runs
  # and has nothing to print.
  [ "$(kn get pod "$pod" -o jsonpath='{.status.phase}')" = Pending ] || fail "$pod is not Pending"
  tuples_printed && fail "the sink printed tuples while the Beacon cannot run"

  log "Tag ib on the node: one of two tags, the pod must stay unschedulable"
  k label node "$NODE" --overwrite tags.streams.ibm.com/ib=
  sleep "$SETTLE"
  unschedulable || fail "$pod was scheduled on a node with one of its pool's two tags"
  kn get pods -o wide

  log "Tag blue on the node, through streams.ibm.com/hostpool: the pod must run"
  k label node "$NODE" --overwrite streams.ibm.com/hostpool=blue
  wait_for "job $JOB to be submitted" "$TIMEOUT" job_submitted
  wait_for "2 running PE pods" "$TIMEOUT" pes_running 2
  kn get pods -o wide
  [ "$(kn get pod "$pod" -o jsonpath='{.spec.nodeName}')" = "$NODE" ] \
    || fail "$pod does not run on $NODE"

  log "Waiting for the sink to print $MIN_TUPLES tuples of the Beacon"
  wait_for "$MIN_TUPLES tuples" "$TIMEOUT" tuples_printed
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 | grep -E "$SINK_PATTERN" | tail -n 5

  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 --prefix > "$ARTIFACTS/pe-logs.txt" 2>&1 || true
  kn logs "deployment/$RELEASE" -c controller > "$ARTIFACTS/controller.log" 2>&1 || true

  log "Deleting job $JOB"
  kn delete streamsjob "$JOB" --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  [ -z "$(kn get streamspes -o name)" ] || fail "processing elements left after the job was deleted"
  unlabel_node
}

main() {
  mkdir -p "$ARTIFACTS"
  trap cleanup EXIT
  for tool in docker "$KIND" "$KUBECTL" "$HELM"; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  build_sab
  create_cluster
  install_chart
  upload_bundle
  run_placement_job
  check_controller_log
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

main "$@"
