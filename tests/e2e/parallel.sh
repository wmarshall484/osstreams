#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of parallel region widths on Kubernetes. The SPL application
# tests/e2e/parallel has a parallel region of width 2 whose channels tag every
# tuple with their channel number and the width they run with; the sink prints
# them. Submitted with legacy fusion, each channel runs in its own processing
# element: width + 2 PE pods. The width of the region is then changed, through
# its ParallelRegion resource, the ways users and autoscalers change it:
#
#  1. kubectl scale --replicas=3 (the scale subresource);
#  2. kubectl patch of spec.width to 1;
#  3. two kubectl scale in a row, to 3 then 4: the second waits for the job to
#     be resubmitted with the first;
#  4. a HorizontalPodAutoscaler with minReplicas = maxReplicas = 2, which sets
#     the width to 2 through the scale subresource (no metrics needed: the
#     autoscaler brings the replicas within its bounds before it reads any);
#  5. kubectl scale --replicas=0, which the CRD refuses;
#  6. the controller's REST API, as a user calls it (kubectl port-forward and
#     curl): PUT /api/state/job/<job>/pr/<alias>/width 3 is refused (401)
#     without the token and with a wrong one, and applied with the token of
#     the API's secret; GET .../width then answers 3.
#
# After each change the job must be resubmitted (Submitted, next generation),
# the region's status.width and the scale subresource (kubectl get
# --subresource=scale) must report the width, its status.selector must select
# exactly the running PE pods of the channels, the number of PE pods must
# follow the width, and every channel must deliver tuples tagged with the new
# width to the sink. A summary of each step is written to
# $ARTIFACTS/parallel-summary.txt, the PEs' throughput and congestion metrics
# to $ARTIFACTS/parallel-metrics.txt.
#
# Usage: tests/e2e/parallel.sh
#
# Needs what kind.sh needs.
#
# Environment: as kind.sh (RUNTIME_IMAGE, SAB, CLUSTER (default
# osstreams-e2e-parallel), KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY, ARTIFACTS
# (default build/e2e/parallel), KEEP, TIMEOUT), and
#   MIN_PER_CHANNEL  tuples each channel must deliver at each width (default 20)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

# Run on its own, it tests its own application: the environment only gives
# what kind.sh reads (RUNTIME_IMAGE, CLUSTER, ARTIFACTS...) and
# MIN_PER_CHANNEL. tests/e2e/autoscale.sh sources this file for its checks,
# with an application of its own: it sets the variables below before, and
# SUMMARY and METRICS after.
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  export APP_DIR=$ROOT/tests/e2e/parallel
  export MAIN_COMPOSITE=e2e.parallel::Main
  export APP_OUT=$ROOT/build/e2e/parallel-app
  export JOB=parallel
  export JOB_MANIFEST=$ROOT/tests/e2e/manifests/parallel-job.yaml
  export SAB_NAME=e2e.parallel.Main.sab
  # The sink prints a line per tuple: its 4th and 5th fields are the channel
  # and the width (channel_counts).
  export SINK_PATTERN='^PRS received seq=[0-9]+ channel=[0-9]+ width=[0-9]+$'
  export CLUSTER=${CLUSTER:-osstreams-e2e-parallel}
  export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/parallel}
fi
MIN_PER_CHANNEL=${MIN_PER_CHANNEL:-20}

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

# The ParallelRegion of the region Tagged: <job>-<region index>.
PR=$JOB-0
# The PEs other than the channels: the Beacon and the sink.
OTHER_PES=2
HPA=$JOB-width
# ARTIFACTS is absolute now (kind.sh).
SUMMARY=$ARTIFACTS/parallel-summary.txt
METRICS=$ARTIFACTS/parallel-metrics.txt

job_generation_submitted() {
  [ "$(kn get streamsjob "$JOB" -o jsonpath='{.spec.status}/{.spec.generationId}')" = "Submitted/$1" ]
}

job_generation() {
  kn get streamsjob "$JOB" -o jsonpath='{.spec.generationId}'
}

pr_exists() {
  kn get streamspr "$PR" > /dev/null
}

pr_gone() {
  ! kn get streamspr "$PR" > /dev/null 2>&1
}

# The HorizontalPodAutoscaler set the width to its minReplicas through the
# scale subresource.
hpa_rescaled() {
  local messages
  messages=$(kn get events -o jsonpath='{.items[*].message}' \
    --field-selector "involvedObject.kind=HorizontalPodAutoscaler,involvedObject.name=$HPA,reason=SuccessfulRescale")
  [[ $messages == *"New size: 2"* ]]
}

status_width_is() {
  [ "$(kn get streamspr "$PR" -o jsonpath='{.status.width}')" = "$1" ]
}

# "<channel> <tuples>" for the sink's tuples tagged with width $1.
channel_counts() {
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 2> /dev/null | grep -E "$SINK_PATTERN" \
    | awk -v w="width=$1" '$5 == w { split($4, c, "="); n[c[2]]++ }
        END { for (k in n) print k, n[k] }' | sort -n
}

# Every channel 0..$1-1 delivered MIN_PER_CHANNEL tuples tagged with width $1.
channels_deliver() {
  local width=$1 counts c n
  counts=$(channel_counts "$width")
  for ((c = 0; c < width; c++)); do
    n=$(awk -v c="$c" '$1 == c { print $2 }' <<< "$counts")
    [ "${n:-0}" -ge "$MIN_PER_CHANNEL" ] || return 1
  done
}

# Keep the throughput and congestion metrics of the PEs at width $1 (what an
# autoscaler would query): $METRICS.
save_metrics() {
  local pod
  for pod in $(kn get pods -l "$PE_SELECTOR" --field-selector=status.phase=Running \
    -o jsonpath='{.items[*].metadata.name}'); do
    echo "## width=$1 pod=$pod"
    k get --raw "/api/v1/namespaces/$NAMESPACE/pods/$pod:9696/proxy/metrics" 2> /dev/null \
      | grep -E '^(op_input_n_tuples_processed|op_output_n_tuples_submitted|op_input_n_tuples_queued|pe_output_congestion_factor)\{' || true
  done >> "$METRICS"
}

# Check that the job runs the region with width $1, as generation $2.
check_width() {
  local width=$1 generation=$2 scale spec_replicas status_replicas selector selected counts
  log "Checking width $width (job generation $generation)"
  wait_for "the job to be submitted as generation $generation" "$TIMEOUT" \
    job_generation_submitted "$generation"
  wait_for "status.width $width" "$TIMEOUT" status_width_is "$width"
  wait_for "$((width + OTHER_PES)) running PE pods" "$TIMEOUT" pes_running "$((width + OTHER_PES))"
  wait_for "every channel to deliver $MIN_PER_CHANNEL tuples at width $width" "$TIMEOUT" \
    channels_deliver "$width"
  # What kubectl scale, the HorizontalPodAutoscaler and KEDA read.
  scale=$(kn get streamspr "$PR" --subresource=scale \
    -o jsonpath='{.spec.replicas}|{.status.replicas}|{.status.selector}')
  IFS='|' read -r spec_replicas status_replicas selector <<< "$scale"
  [ "$spec_replicas" = "$width" ] || fail "scale spec.replicas is $spec_replicas, not $width"
  [ "$status_replicas" = "$width" ] || fail "scale status.replicas is $status_replicas, not $width"
  [ -n "$selector" ] || fail "the scale subresource has no selector"
  # The selector selects the running pods of the channels, and only them.
  selected=$(kn get pods -l "$selector" --field-selector=status.phase=Running -o name | wc -l)
  [ "$selected" -eq "$width" ] || fail "the selector $selector selects $selected running pods, not $width"
  counts=$(channel_counts "$width" | awk '{ printf "%s%s=%s", sep, $1, $2; sep = " " }')
  save_metrics "$width"
  kn get streamspr "$PR"
  kn get pods -l "$PE_SELECTOR" -L streams.ibm.com/pe,streams.ibm.com/generation,streams.ibm.com/launch-count
  printf 'width=%s generation=%s pe_pods=%s selected_pods=%s selector="%s" tuples_per_channel: %s\n' \
    "$width" "$generation" "$((width + OTHER_PES))" "$selected" "$selector" "$counts" \
    | tee -a "$SUMMARY"
}

run_parallel_job() {
  local generation
  rm -f "$SUMMARY" "$METRICS"
  log "Submitting job $JOB"
  kn apply -f "$JOB_MANIFEST"
  wait_for "parallel region $PR" "$TIMEOUT" pr_exists
  check_width 2 0

  log "kubectl scale streamspr/$PR --replicas=3"
  kn scale "streamspr/$PR" --replicas=3
  check_width 3 1

  log "kubectl patch streamspr $PR: spec.width 1"
  kn patch streamspr "$PR" --type merge -p '{"spec":{"width":1}}'
  check_width 1 2

  # The second width arrives while the job is being resubmitted with the first.
  log "kubectl scale streamspr/$PR --replicas=3, then --replicas=4"
  kn scale "streamspr/$PR" --replicas=3
  kn scale "streamspr/$PR" --replicas=4
  wait_for "status.width 4" "$TIMEOUT" status_width_is 4
  generation=$(job_generation)
  [ "$generation" -ge 3 ] || fail "job generation $generation after two width changes from generation 2"
  check_width 4 "$generation"

  log "HorizontalPodAutoscaler $HPA: minReplicas 2, maxReplicas 2"
  kn apply -f - <<YAML
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: $HPA
spec:
  scaleTargetRef:
    apiVersion: streams.ibm.com/v1
    kind: ParallelRegion
    name: $PR
  minReplicas: 2
  maxReplicas: 2
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: 80
YAML
  check_width 2 $((generation + 1))
  kn get hpa "$HPA"
  kn describe hpa "$HPA" > "$ARTIFACTS/hpa-describe.txt" 2>&1 || true
  wait_for "the HorizontalPodAutoscaler's rescale event" "$TIMEOUT" hpa_rescaled
  kn get events --field-selector "involvedObject.kind=HorizontalPodAutoscaler,involvedObject.name=$HPA"
  kn delete hpa "$HPA"

  log "kubectl scale streamspr/$PR --replicas=0 must be refused"
  if kn scale "streamspr/$PR" --replicas=0; then
    fail "the API server accepted width 0"
  fi
  [ "$(kn get streamspr "$PR" -o jsonpath='{.spec.width}')" = 2 ] || fail "spec.width changed"

  # The REST API wants the token of its secret (kind.sh api_request: kubectl
  # port-forward, and curl, which reads the header on its standard input).
  local alias path status
  alias=$(kn get streamspr "$PR" -o jsonpath='{.spec.alias}')
  path=/api/state/job/$JOB/pr/$alias/width
  log "PUT $path 3 through the REST API: refused without the token, applied with it"
  status=$(api_request none PUT "$path" 3)
  [ "$status" = 401 ] || fail "PUT $path without the token answered $status, not 401"
  status=$(api_request wrong PUT "$path" 3)
  [ "$status" = 401 ] || fail "PUT $path with a wrong token answered $status, not 401"
  sleep 5
  [ "$(kn get streamspr "$PR" -o jsonpath='{.spec.width}')" = 2 ] || fail "a refused request changed spec.width"
  status=$(api_request token PUT "$path" 3)
  [ "$status" = 204 ] || fail "PUT $path with the token answered $status, not 204"
  check_width 3 $((generation + 2))
  status=$(API_BODY=$ARTIFACTS/rest-width.txt api_request token GET "$path")
  [ "$status" = 200 ] && [ "$(cat "$ARTIFACTS/rest-width.txt")" = 3 ] \
    || fail "GET $path answered $status, $(cat "$ARTIFACTS/rest-width.txt" 2> /dev/null)"
  echo "REST API: PUT $path refused without the token and with a wrong one (401), applied with it (204); GET answers 3" \
    | tee -a "$SUMMARY"

  mkdir -p "$ARTIFACTS"
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 --prefix > "$ARTIFACTS/pe-logs.txt" 2>&1 || true
  kn logs "deployment/$RELEASE" -c controller > "$ARTIFACTS/controller.log" 2>&1 || true
  log "Summary"
  cat "$SUMMARY"

  log "Deleting job $JOB"
  kn delete streamsjob "$JOB" --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  [ -z "$(kn get streamspes -o name)" ] || fail "processing elements left after the job was deleted"
  wait_for "the parallel region to be deleted" "$TIMEOUT" pr_gone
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
  run_parallel_job
  check_controller_log
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
