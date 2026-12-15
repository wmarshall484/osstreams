#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of jobs pinned to a bundle of an OCI registry. The job is
# the parallel region application of tests/e2e/parallel.sh (a region of width
# 2, legacy fusion: width + 2 PE pods), its bundle (A) pushed to the registry
# of tests/e2e/oci.sh that wants a user name and password, by tag
# (e2e/parallel:1.0), the credentials in a kubernetes.io/dockerconfigjson
# secret, pull policy Always. The bundle repository has no persistent volume.
# When the job is submitted the controller pins it to what the tag names then
# (the job's annotation streams.ibm.com/bundle: manifest and bundle digests);
# the init container of every PE pod pulls that bundle by digest, and the PE
# container reads it from there. Then:
#
#  1. The tag moves to another bundle (B: A with one more file, so another
#     digest), and a second job with the same URL is submitted: it is pinned
#     to B, and the controller stores B in the repository under the name A
#     had (PEs that restarted read B from there before). A PE pod of the
#     first job is deleted: the PE is launched again and its init container
#     pulls A, by digest (its log says so, and the registry served no
#     manifest meanwhile); the PE runs, and the sink goes on printing tuples.
#  2. The controller pod is deleted: the new one starts with an empty bundle
#     repository. Another PE pod is deleted: the PE is launched again, pulls
#     A from the registry and runs (it failed until a resubmission before).
#  3. The width of the region goes to 3 (kubectl scale) while the tag names
#     B and the repository is empty: the controller builds the new generation
#     from the pinned bundle, pulled by digest (no manifest), the job is
#     Submitted as generation 1 with 5 PE pods that all pull A, and every
#     channel delivers tuples of width 3.
#
# Throughout, the registry credentials are mounted into the init containers
# only: the PE containers (their environment, the PE process's, their file
# system), the resources of the namespace but the secret and the logs have
# none of them; the PE containers have no bundle repository password either.
# A summary of each step is written to $ARTIFACTS/oci-pin-summary.txt.
#
# Usage: tests/e2e/oci-pin.sh
#
# Needs what tests/e2e/oci.sh needs, and python3 (to make bundle B).
#
# Environment: as tests/e2e/oci.sh (RUNTIME_IMAGE, SAB (the bundle of
# tests/e2e/parallel), CLUSTER (default osstreams-e2e-oci-pin),
# KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY, ARTIFACTS (default
# build/e2e/oci-pin), KEEP, TIMEOUT, ORAS, REGISTRY_IMAGE, REGISTRY_PORT), and
#   MIN_TUPLES       tuples the sink must print after each relaunch (default 20)
#   MIN_PER_CHANNEL  tuples each channel must deliver at each width (default 20)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export APP_DIR=$ROOT/tests/e2e/parallel
export MAIN_COMPOSITE=e2e.parallel::Main
export APP_OUT=$ROOT/build/e2e/parallel-app
export JOB=pinned
export SAB_NAME=e2e.parallel.Main.sab
export SINK_PATTERN='^PRS received seq=[0-9]+ channel=[0-9]+ width=[0-9]+$'
export CLUSTER=${CLUSTER:-osstreams-e2e-oci-pin}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/oci-pin}
MIN_PER_CHANNEL=${MIN_PER_CHANNEL:-20}

# shellcheck source=tests/e2e/oci.sh
source "$ROOT/tests/e2e/oci.sh"

PR=$JOB-0
OTHER_PES=2
SECRET=e2e-registry
REFERENCE=$AUTH_REGISTRY:5000/e2e/parallel:1.0
CONTROLLER_SELECTOR="app.kubernetes.io/instance=$RELEASE,app.kubernetes.io/component=controller"
SUMMARY=$ARTIFACTS/oci-pin-summary.txt

# make_bundle_b: bundle A with one more file, in its own directory under the
# same file name (oras pushes the file name as the layer's title).
make_bundle_b() {
  SAB_B=$ARTIFACTS/bundle-b/$(basename "$SAB")
  mkdir -p "$(dirname "$SAB_B")"
  python3 - "$SAB" "$SAB_B" << 'PY'
import sys
import zipfile

source, target = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(source) as a, zipfile.ZipFile(target, "w", zipfile.ZIP_DEFLATED) as b:
    for item in a.infolist():
        b.writestr(item, a.read(item.filename))
    b.writestr("e2e-bundle-b.txt", "bundle B of tests/e2e/oci-pin.sh\n")
PY
  echo "Bundle A: $(sha256_of "$SAB") ($(stat -c %s "$SAB") bytes)"
  echo "Bundle B: $(sha256_of "$SAB_B") ($(stat -c %s "$SAB_B") bytes)"
}

# push_to_tag FILE: oras push of the bundle FILE to the tag; prints the manifest digest.
push_to_tag() {
  (cd "$(dirname "$1")" && "$ORAS" push --plain-http --username "$REGISTRY_USER" --password-stdin \
    "localhost:$AUTH_REGISTRY_PORT/e2e/parallel:1.0" "$(basename "$1"):$MEDIA_TYPE" \
    <<< "$REGISTRY_PASSWORD" > /dev/null)
  "$ORAS" resolve --plain-http --username "$REGISTRY_USER" --password-stdin \
    "localhost:$AUTH_REGISTRY_PORT/e2e/parallel:1.0" <<< "$REGISTRY_PASSWORD"
}

# The manifest requests of the repository that the registry served so far:
# the lines of its access log ("GET /v2/... HTTP/1.1"), written as each
# request completes. Its debug log also names the path in trace spans, but
# exports them in batches seconds later: counting those would charge a
# request made before a check to the step after it.
manifest_requests() {
  docker logs "$AUTH_REGISTRY" 2>&1 \
    | grep -cE '"(GET|HEAD) /v2/e2e/parallel/manifests/[^" ]* HTTP/' || true
}

# apply_job NAME: a job of the bundle by tag, with the secret, pull policy Always.
apply_job() {
  kn apply -f - << EOF
apiVersion: streams.ibm.com/v1
kind: Job
metadata:
  name: $1
spec:
  bundle:
    name: $SAB_NAME
    url: oci://$REFERENCE
    secret: $SECRET
    pullPolicy: Always
  fusion:
    legacy: true
  processingElement:
    restartDeletedPod: true
EOF
}

job_generation_submitted() {
  [ "$(kn get streamsjob "$1" -o jsonpath='{.spec.status}/{.spec.generationId}')" = "Submitted/$2" ]
}

status_width_is() {
  [ "$(kn get streamspr "$PR" -o jsonpath='{.status.width}')" = "$1" ]
}

# "<channel> <tuples>" for the sink's tuples tagged with width $1.
channel_counts() {
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 --max-log-requests 20 2> /dev/null | grep -E "$SINK_PATTERN" \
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

# The tuples the sink printed, over the current PE pods.
sink_lines() {
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 --max-log-requests 20 2> /dev/null | grep -cE "$SINK_PATTERN" || true
}

sink_printed_more_than() {
  [ "$(sink_lines)" -ge $(($1 + MIN_TUPLES)) ]
}

# The running pod of PE $1 (its ID) that is not $2.
pod_of_pe() {
  kn get pods -l "$PE_SELECTOR,streams.ibm.com/pe=$1" --field-selector=status.phase=Running \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
    | grep -vx "${2:-}" | head -n 1 || true
}

pe_relaunched() {
  [ -n "$(pod_of_pe "$1" "$2")" ]
}

# relaunch_pe ID: delete the pod of PE ID, wait for the PE to run again in
# another pod, check that its init container pulled bundle A and that the
# sink goes on. Prints the new pod.
relaunch_pe() {
  local pe=$1 pod new launches before
  pod=$(pod_of_pe "$pe")
  [ -n "$pod" ] || fail "PE $pe has no running pod"
  launches=$(kn get streamspe "$JOB-$pe" -o jsonpath='{.spec.launchCount}')
  log "Deleting pod $pod of PE $pe (launch $launches)"
  kn delete pod "$pod" --wait=false
  wait_for "PE $pe to run again" "$TIMEOUT" pe_relaunched "$pe" "$pod"
  new=$(pod_of_pe "$pe" "$pod")
  echo "PE $pe runs again in pod $new, launch $(kn get streamspe "$JOB-$pe" -o jsonpath='{.spec.launchCount}')"
  check_pulled "$new" "$SAB"
  before=$(sink_lines)
  wait_for "the sink to print $MIN_TUPLES more tuples" "$TIMEOUT" sink_printed_more_than "$before"
  RELAUNCHED=$new
}

# A controller pod other than $1 runs and is ready.
controller_pod() {
  kn get pods -l "$CONTROLLER_SELECTOR" -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
    | head -n 1
}

# redis-cli in the repository container of the controller pod that is not
# being deleted (oci.sh's runs it in any pod of the deployment).
repository() {
  # shellcheck disable=SC2046
  kn exec "$(controller_pod)" -c repository -- redis-cli $(repository_tls_args) "$@"
}

controller_replaced() {
  local pod
  pod=$(controller_pod)
  [ -n "$pod" ] && [ "$pod" != "$1" ] \
    && [ "$(kn get pod "$pod" -o jsonpath='{.status.containerStatuses[?(@.name=="controller")].ready}')" = true ] \
    && [ "$(kn get pod "$pod" -o jsonpath='{.status.containerStatuses[?(@.name=="repository")].ready}')" = true ]
}

second_job_pinned() {
  [[ "$(pin_of "$JOB-b")" == *"\"blob\":\"$(sha256_of "$SAB_B")\""* ]]
}

main_pin() {
  mkdir -p "$ARTIFACTS"
  rm -f "$SUMMARY"
  trap oci_cleanup EXIT
  for tool in docker curl python3 "$KIND" "$KUBECTL" "$HELM" "$ORAS"; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  "$ORAS" version
  build_sab
  make_bundle_b
  start_registries
  local manifest_a manifest_b requests pod_a pod_b
  log "Pushing bundle A to $REFERENCE"
  manifest_a=$(push_to_tag "$SAB")
  echo "Manifest of A: $manifest_a"
  create_cluster
  connect_registries
  install_chart
  [ -z "$(repository HKEYS apps)" ] || fail "the bundle repository is not empty"
  kn create secret docker-registry "$SECRET" \
    --docker-server="$AUTH_REGISTRY:5000" \
    --docker-username="$REGISTRY_USER" --docker-password="$REGISTRY_PASSWORD" \
    --dry-run=client -o yaml | kn apply -f -

  log "Submitting job $JOB: oci://$REFERENCE, pinned at submission"
  apply_job "$JOB"
  wait_for "job $JOB to be submitted" "$TIMEOUT" job_generation_submitted "$JOB" 0
  wait_for "$((2 + OTHER_PES)) running PE pods" "$TIMEOUT" pes_running $((2 + OTHER_PES))
  wait_for "every channel to deliver $MIN_PER_CHANNEL tuples at width 2" "$TIMEOUT" channels_deliver 2
  kn get pods -l "$PE_SELECTOR" -L streams.ibm.com/pe,streams.ibm.com/launch-count
  check_pinned "$JOB" "$manifest_a" "$SAB"
  for pod_a in $(pe_pods_of "$JOB"); do
    check_pulled "$pod_a" "$SAB"
  done
  check_password_hidden
  check_registry_credentials_hidden "$SECRET" "$JOB"
  echo "submitted: pinned to $(sha256_of "$SAB") (manifest $manifest_a); $((2 + OTHER_PES)) PE pods pull it" \
    | tee -a "$SUMMARY"

  log "1. The tag moves to bundle B; a second job pulls it into the repository"
  manifest_b=$(push_to_tag "$SAB_B")
  echo "Manifest of B: $manifest_b"
  [ "$manifest_b" != "$manifest_a" ] || fail "the tag did not move"
  requests=$(manifest_requests)
  apply_job "$JOB-b"
  wait_for "job $JOB-b to be submitted" "$TIMEOUT" job_generation_submitted "$JOB-b" 0
  wait_for "job $JOB-b to be pinned to B" "$TIMEOUT" second_job_pinned
  check_pinned "$JOB-b" "$manifest_b" "$SAB_B"
  # The count sees the tag resolved for the second job: the checks below,
  # that it does not grow, could not fail if it counted nothing.
  [ "$(manifest_requests)" -gt "$requests" ] \
    || fail "the registry's access log shows no manifest request for job $JOB-b"
  # What PEs that restarted read before: B.
  [ "$(repository HSTRLEN apps "$SAB_NAME")" = "$(stat -c %s "$SAB_B")" ] \
    || fail "the repository does not hold bundle B under $SAB_NAME"
  [[ "$(repository HGET apps:sources "$SAB_NAME")" == *"\"manifest\":\"$manifest_b\""* ]] \
    || fail "the repository's record of $SAB_NAME is not from manifest $manifest_b"
  kn delete streamsjob "$JOB-b" --wait=true --timeout "${TIMEOUT}s"
  check_pinned "$JOB" "$manifest_a" "$SAB"
  requests=$(manifest_requests)
  relaunch_pe 1
  pod_a=$RELAUNCHED
  [ "$(manifest_requests)" = "$requests" ] || fail "the relaunch asked the registry for a manifest"
  echo "tag moved to $(sha256_of "$SAB_B") and the repository holds it: PE 1 relaunched in $pod_a pulled $(sha256_of "$SAB"), no manifest request; the sink goes on" \
    | tee -a "$SUMMARY"

  log "2. A new controller pod, with an empty bundle repository"
  local controller
  controller=$(controller_pod)
  kn logs "$controller" -c controller > "$ARTIFACTS/controller-1.log" 2>&1 || true
  kn delete pod "$controller" --wait=false
  wait_for "a new controller pod" "$TIMEOUT" controller_replaced "$controller"
  echo "new controller pod: $(controller_pod)"
  [ -z "$(repository HKEYS apps)" ] || fail "the bundle repository of the new controller pod is not empty"
  relaunch_pe 0
  pod_b=$RELAUNCHED
  echo "new controller pod, empty repository: PE 0 relaunched in $pod_b pulled $(sha256_of "$SAB") from the registry and runs" \
    | tee -a "$SUMMARY"

  log "3. Width 3, while the tag names B and the repository is empty"
  requests=$(manifest_requests)
  kn scale "streamspr/$PR" --replicas=3
  wait_for "job $JOB to be submitted as generation 1" "$TIMEOUT" job_generation_submitted "$JOB" 1
  wait_for "status.width 3" "$TIMEOUT" status_width_is 3
  wait_for "$((3 + OTHER_PES)) running PE pods" "$TIMEOUT" pes_running $((3 + OTHER_PES))
  wait_for "every channel to deliver $MIN_PER_CHANNEL tuples at width 3" "$TIMEOUT" channels_deliver 3
  kn get pods -l "$PE_SELECTOR" -L streams.ibm.com/pe,streams.ibm.com/generation,streams.ibm.com/launch-count
  check_pinned "$JOB" "$manifest_a" "$SAB"
  for pod_a in $(pe_pods_of "$JOB"); do
    check_pulled "$pod_a" "$SAB"
  done
  [ "$(manifest_requests)" = "$requests" ] || fail "the width change asked the registry for a manifest"
  local controller_log
  controller_log=$(kn logs "$(controller_pod)" -c controller --tail=-1 2>&1) || true
  grep -E "pulled as pinned|is the pinned" <<< "$controller_log" || fail "the controller did not load the pinned bundle"
  [ -z "$(repository HKEYS apps)" ] || fail "the controller stored the pinned bundle in the repository"
  echo "width 3 as generation 1: $((3 + OTHER_PES)) PE pods pull $(sha256_of "$SAB"), every channel delivers; no manifest request" \
    | tee -a "$SUMMARY"
  check_password_hidden
  check_registry_credentials_hidden "$SECRET" "$JOB"
  check_controller_log

  mkdir -p "$ARTIFACTS"
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 --prefix --max-log-requests 20 > "$ARTIFACTS/pe-logs.txt" 2>&1 || true
  kn logs -l "$PE_SELECTOR" -c bundle --tail=-1 --prefix --max-log-requests 20 > "$ARTIFACTS/bundle-logs.txt" 2>&1 || true
  kn logs "$(controller_pod)" -c controller > "$ARTIFACTS/controller-2.log" 2>&1 || true
  log "Summary"
  cat "$SUMMARY"

  log "Deleting job $JOB"
  kn delete streamsjob "$JOB" --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

main_pin "$@"
