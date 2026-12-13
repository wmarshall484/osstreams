#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of imported and exported streams on Kubernetes: two jobs
# whose processing elements connect through what the controller's REST API
# tells them, every request with the API's token. The applications of
# tests/e2e/importexport run as two jobs, each in one PE:
#
#  - ie-exporter: a Beacon whose stream is exported with the property
#    topic = "unset", which its PE changes to "e2e.numbers" when it starts
#    (setOutputPortExportProperties: PUT
#    /api/subscriptions/job/ie-exporter/pe/<pe>/export/<port>/properties);
#  - ie-importer: imports the streams with topic == "e2e.numbers" and prints
#    every tuple.
#
# The controller matches the export with the import (Export and Import
# resources) and signals the PEs, which read their subscriptions (GET
# /api/subscriptions/job/<job>/pe/<pe>); the exporting PE looks up the job of
# the importing PE (GET /api/state/job/by-id/<id>/name) and connects to it.
# The importer's sink must print MIN_TUPLES tuples of the exporter, the Export
# resource must have the property the PE set, every PE must report full
# connectivity, and the controller must have refused no request of a PE. The
# token must be in no resource or log.
#
# Usage: tests/e2e/importexport.sh
#
# Needs what kind.sh needs.
#
# Environment: as kind.sh (RUNTIME_IMAGE, CLUSTER (default
# osstreams-e2e-importexport), KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY,
# ARTIFACTS (default build/e2e/importexport), KEEP, TIMEOUT, MIN_TUPLES), and
#   SAB_EXPORTER, SAB_IMPORTER  prebuilt bundles of e2e.importexport::Exporter
#                               and ::Importer; compiled with sc when empty
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export APP_DIR=$ROOT/tests/e2e/importexport
export CLUSTER=${CLUSTER:-osstreams-e2e-importexport}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/importexport}
export SINK_PATTERN='^IE received seq=[0-9]+$'
SAB_EXPORTER=${SAB_EXPORTER:+$(realpath -m "$SAB_EXPORTER")}
SAB_IMPORTER=${SAB_IMPORTER:+$(realpath -m "$SAB_IMPORTER")}

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

# The PEs of both jobs (kind.sh's checks of PE pods use it).
PE_SELECTOR="app=streams,svc=pe"

EXPORTER=ie-exporter
IMPORTER=ie-importer
SUMMARY=$ARTIFACTS/importexport-summary.txt

# Compile (or take) the bundle of e2e.importexport::$1: prints its path.
bundle() {
  local main=$1 given=$2
  MAIN_COMPOSITE=e2e.importexport::$main
  SAB_NAME=e2e.importexport.$main.sab
  APP_OUT=$ROOT/build/e2e/importexport-$main
  SAB=$given
  build_sab > "$ARTIFACTS/sc-$main.log" 2>&1 || {
    cat "$ARTIFACTS/sc-$main.log"
    fail "cannot compile $MAIN_COMPOSITE"
  }
  echo "$SAB"
}

# Upload the bundle $1 as $2.
upload() {
  SAB=$1 SAB_NAME=$2
  upload_bundle
}

job_selector() {
  echo "app=streams,svc=pe,streams.ibm.com/job=$1"
}

# Job $1 is Submitted, with $2 running PE pods.
job_runs() {
  [ "$(kn get streamsjob "$1" -o jsonpath='{.spec.status}')" = Submitted ] \
    && [ "$(kn get pods -l "$(job_selector "$1")" --field-selector=status.phase=Running -o name | wc -l)" -eq "$2" ]
}

# The PE of job $1 printed a line that matches $2.
job_printed() {
  local logs
  logs=$(kn logs -l "$(job_selector "$1")" -c pe --tail=-1 2> /dev/null) || return 1
  grep -qE "$2" <<< "$logs"
}

# The importer's sink printed MIN_TUPLES tuples.
imported() {
  local logs
  logs=$(kn logs -l "$(job_selector "$IMPORTER")" -c pe --tail=-1 2> /dev/null) || return 1
  [ "$(grep -cE "$SINK_PATTERN" <<< "$logs")" -ge "$MIN_TUPLES" ]
}

# The Export resource of the exporter has the property its PE set.
export_property_set() {
  kn get streamsexports -l "streams.ibm.com/job=$EXPORTER" -o yaml | grep -q 'e2e\.numbers'
}

run_jobs() {
  rm -f "$SUMMARY"
  log "Submitting jobs $EXPORTER and $IMPORTER"
  kn apply -f "$ROOT/tests/e2e/manifests/ie-importer.yaml"
  kn apply -f "$ROOT/tests/e2e/manifests/ie-exporter.yaml"
  wait_for "job $IMPORTER to run" "$TIMEOUT" job_runs "$IMPORTER" 1
  wait_for "job $EXPORTER to run" "$TIMEOUT" job_runs "$EXPORTER" 1
  kn get streamsjobs,streamspes,streamsexports,streamsimports -o wide
  kn get pods -o wide

  log "The exporting PE sets the properties of its export through the REST API"
  wait_for "the exporter to set its export properties" "$TIMEOUT" \
    job_printed "$EXPORTER" '^IE export properties set rc='
  job_printed "$EXPORTER" '^IE export properties set rc=0$' \
    || fail "setOutputPortExportProperties failed: $(kn logs -l "$(job_selector "$EXPORTER")" -c pe --tail=-1 | grep '^IE export')"
  wait_for "the Export resource to have the property topic e2e.numbers" "$TIMEOUT" export_property_set

  log "Waiting for the importer to print $MIN_TUPLES tuples of the exporter"
  wait_for "$MIN_TUPLES imported tuples" "$TIMEOUT" imported
  kn logs -l "$(job_selector "$IMPORTER")" -c pe --tail=-1 | grep -E "$SINK_PATTERN" | tail -n 5

  local job
  for job in "$EXPORTER" "$IMPORTER"; do
    JOB=$job
    wait_for "the PEs of $job to report full connectivity" "$TIMEOUT" pes_fully_connected
  done
  kn get streamspes -o custom-columns=NAME:.metadata.name,JOB:.spec.jobName,CONNECTIVITY:.spec.connectivity
  check_no_pe_refused
  check_password_hidden

  mkdir -p "$ARTIFACTS"
  kn logs -l app=streams,svc=pe -c pe --tail=-1 --prefix > "$ARTIFACTS/pe-logs.txt" 2>&1 || true
  kn get streamsexports,streamsimports -o yaml > "$ARTIFACTS/imports-exports.yaml" 2>&1 || true
  printf 'export properties set by the PE (rc=0), Export resource updated, %s tuples imported, PEs fully connected, no refused PE request\n' \
    "$(kn logs -l "$(job_selector "$IMPORTER")" -c pe --tail=-1 | grep -cE "$SINK_PATTERN")" | tee -a "$SUMMARY"

  log "Deleting the jobs"
  kn delete streamsjob "$EXPORTER" "$IMPORTER" --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  [ -z "$(kn get streamspes -o name)" ] || fail "processing elements left after the jobs were deleted"
}

main() {
  mkdir -p "$ARTIFACTS"
  trap cleanup EXIT
  for tool in docker "$KIND" "$KUBECTL" "$HELM"; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  log "Compiling the applications"
  SAB_EXPORTER=$(bundle Exporter "$SAB_EXPORTER")
  SAB_IMPORTER=$(bundle Importer "$SAB_IMPORTER")
  create_cluster
  install_chart
  upload "$SAB_EXPORTER" e2e.importexport.Exporter.sab
  upload "$SAB_IMPORTER" e2e.importexport.Importer.sab
  run_jobs
  check_controller_log
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

main "$@"
