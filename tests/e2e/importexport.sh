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
# tokens must be in no resource or log.
#
# With data-plane TLS, a third job, ie-pair (e2e.importexport::Pair: a
# source and a sink in two PEs, no import), runs too: from the exporter's PE
# container, with its job's certificate (valid, of the installation's CA), a
# TLS client completes the handshake (it verifies the server) and is then
# refused by the data port of ie-pair's sink, which imports no stream: the
# port closes the connection, and its PE logs why.
#
# Revocation: the exporter's PE container gets a copy of ie-pair's
# certificate and key (as someone who took them from one of its PEs would);
# with them, a TLS client is accepted by the data port of the importer,
# which imports streams (a PE of any job of the installation). Then ie-pair
# is deleted: the controller lists its certificate in the CRL that it
# publishes (the config map that every PE mounts), and once the importer's
# PE has read it, the same client is refused (alert certificate revoked),
# and the PE logs why.
#
# The admission policy (tls.dataPlane.admissionPolicy, on here with
# data-plane TLS): another service account of the namespace, which RBAC
# lets write secrets and config maps, may not create a secret of the jobs'
# type, update or delete a job's secret, update the CRLs' config map, nor
# may the cluster's admin delete the CA's secret; it may write other
# secrets. The controller issues the jobs' certificates under it, the
# garbage collector deletes a deleted job's secret, and helm uninstall
# removes it.
#
# Each job has a token of its own, which its PEs send. From the PE container
# of each job, with its token: its own connectivity and subscriptions answer
# (200), and the other job's name too (the cross-job read the name service
# needs); every request about the other job is refused with 403 (its PE's
# connectivity and subscriptions, a change of its import's filter, which
# stays as it was), and so are the instance's state and a width change, which
# only the instance's token may ask for.
#
# Usage: tests/e2e/importexport.sh
#
# Needs what kind.sh needs.
#
# Environment: as kind.sh (RUNTIME_IMAGE, CLUSTER (default
# osstreams-e2e-importexport), KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY,
# ARTIFACTS (default build/e2e/importexport), KEEP, TIMEOUT, MIN_TUPLES), and
#   SAB_EXPORTER, SAB_IMPORTER, SAB_PAIR  prebuilt bundles of
#                               e2e.importexport::Exporter, ::Importer and
#                               ::Pair; compiled with sc when empty
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export APP_DIR=$ROOT/tests/e2e/importexport
export CLUSTER=${CLUSTER:-osstreams-e2e-importexport}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/importexport}
export SINK_RECORD='IE received seq=[0-9]+'
# The admission policy of the data plane's secrets, with data-plane TLS.
export DATA_TLS_POLICY=${DATA_TLS_POLICY:-${DATA_TLS:-true}}
SAB_EXPORTER=${SAB_EXPORTER:+$(realpath -m "$SAB_EXPORTER")}
SAB_IMPORTER=${SAB_IMPORTER:+$(realpath -m "$SAB_IMPORTER")}
SAB_PAIR=${SAB_PAIR:+$(realpath -m "$SAB_PAIR")}

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

# The PEs of both jobs (kind.sh's checks of PE pods use it).
PE_SELECTOR="app=streams,svc=pe"

EXPORTER=ie-exporter
IMPORTER=ie-importer
PAIR=ie-pair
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

# The log of a PE of job $1 has a line that matches $2 (a trace line).
job_printed() {
  local logs
  logs=$(kn logs -l "$(job_selector "$1")" -c pe --tail=-1 2> /dev/null) || return 1
  grep -qE "$2" <<< "$logs"
}

# A PE of job $1 printed the application's line $2, an extended regular
# expression of the whole line (tests/e2e/lib/sink.sh, log_lines).
job_printed_line() {
  local logs
  logs=$(kn logs -l "$(job_selector "$1")" -c pe --tail=-1 2> /dev/null) || return 1
  log_lines "$2" <<< "$logs" > /dev/null
}

# The records of the importer's sink (SINK_RECORD).
imported_records() {
  { kn logs -l "$(job_selector "$IMPORTER")" -c pe --tail=-1 2> /dev/null || true; } \
    | { sink_records "$SINK_RECORD" || true; }
}

# The importer's sink printed MIN_TUPLES tuples.
imported() {
  [ "$(imported_records | wc -l)" -ge "$MIN_TUPLES" ]
}

# The Export resource of the exporter has the property its PE set.
export_property_set() {
  grep -q 'e2e\.numbers' <<< "$(kn get streamsexports -l "streams.ibm.com/job=$EXPORTER" -o yaml)"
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
    job_printed_line "$EXPORTER" 'IE export properties set rc=-?[0-9]+'
  job_printed_line "$EXPORTER" 'IE export properties set rc=0' \
    || fail "setOutputPortExportProperties failed: $(kn logs -l "$(job_selector "$EXPORTER")" -c pe --tail=-1 | log_lines 'IE export properties set rc=-?[0-9]+')"
  wait_for "the Export resource to have the property topic e2e.numbers" "$TIMEOUT" export_property_set

  log "Waiting for the importer to print $MIN_TUPLES tuples of the exporter"
  wait_for "$MIN_TUPLES imported tuples" "$TIMEOUT" imported
  imported_records | tail -n 5

  local job
  for job in "$EXPORTER" "$IMPORTER"; do
    JOB=$job
    wait_for "the PEs of $job to report full connectivity" "$TIMEOUT" pes_fully_connected
  done
  kn get streamspes -o custom-columns=NAME:.metadata.name,JOB:.spec.jobName,CONNECTIVITY:.spec.connectivity
  check_no_pe_refused
  check_password_hidden
  check_job_scope
  # The exporter's tuples crossed to the importer between the certificates of
  # two jobs: each job's PEs have their own, and each data port refuses
  # clients without one.
  if data_tls_on; then
    for job in "$EXPORTER" "$IMPORTER"; do
      JOB=$job PE_SELECTOR=$(job_selector "$job") check_data_plane_tls | tee -a "$SUMMARY"
    done
    [ "$(data_tls_secret "$EXPORTER")" != "$(data_tls_secret "$IMPORTER")" ] \
      || fail "the exporter and the importer have the same data-plane TLS secret"
    echo "the exporter's tuples reached the importer over TLS, each job with its own certificate" | tee -a "$SUMMARY"
    if [ "$DATA_TLS_POLICY" = true ]; then
      check_admission_policy
    fi
    check_other_job_refused
  fi

  mkdir -p "$ARTIFACTS"
  kn logs -l app=streams,svc=pe -c pe --tail=-1 --prefix > "$ARTIFACTS/pe-logs.txt" 2>&1 || true
  kn get streamsexports,streamsimports -o yaml > "$ARTIFACTS/imports-exports.yaml" 2>&1 || true
  printf 'export properties set by the PE (rc=0), Export resource updated, %s tuples imported, PEs fully connected, no refused PE request\n' \
    "$(imported_records | wc -l)" | tee -a "$SUMMARY"

  log "Deleting the jobs"
  kn delete streamsjob "$EXPORTER" "$IMPORTER" "$PAIR" --ignore-not-found --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  [ -z "$(kn get streamspes -o name)" ] || fail "processing elements left after the jobs were deleted"
}

# A PE of job EXPORTER, with its job's certificate, is refused by the data
# port of job PAIR's sink, which imports no stream: the TLS handshake
# succeeds both ways (the client checks the server's certificate), then the
# sink's PE closes the connection, before it reads a byte, and logs why.
check_other_job_refused() {
  local svc port pod out exporter_id pair_id
  log "Job $PAIR: a data port that imports no stream refuses the PE of job $EXPORTER"
  kn apply -f "$ROOT/tests/e2e/manifests/ie-pair.yaml"
  wait_for "job $PAIR to run" "$TIMEOUT" job_runs "$PAIR" 2
  wait_for "the sink of job $PAIR to print tuples" "$TIMEOUT" job_printed_line "$PAIR" 'IE pair seq=[0-9]+'
  JOB=$PAIR PE_SELECTOR=$(job_selector "$PAIR") check_data_plane_tls | tee -a "$SUMMARY"
  read -r svc port <<< "$(data_port "$PAIR")"
  [ -n "$svc" ] && [ -n "$port" ] || fail "no data port of job $PAIR"
  pod=$(pe_pod_of "$EXPORTER")
  # The client, with the exporter's files: it verifies the server (-verify_return_error), then
  # waits for the server (-ign_eof; -brief alone ends at the end of its input): it ends before
  # the timeout only if the server closes the connection.
  # shellcheck disable=SC2016
  out=$(kn exec "$pod" -c pe -- bash -c '
d=${STREAMS_DATA_TLS_DIR:-/etc/streams/data-tls}
o=$(echo hello | timeout 20 openssl s_client -connect "$1" -tls1_3 \
  -cert "$d/tls.crt" -key "$d/tls.key" -CAfile "$d/ca.crt" -verify_return_error -brief -ign_eof 2>&1)
rc=$?
echo "$o" | tail -n 12
echo "exit: $rc"
' probe "$svc.$NAMESPACE:$port" 2>&1 || true)
  echo "$out"
  if ! grep -q "^CONNECTION ESTABLISHED" <<< "$out" || ! grep -q "^Verification: OK" <<< "$out" \
    || ! grep -q "^Peer certificate: .*CN = $PAIR" <<< "$out"; then
    fail "the PE of job $EXPORTER did not complete a TLS handshake with job $PAIR's data port (its certificate verified): $out"
  fi
  ! grep -q "^exit: 124" <<< "$out" \
    || fail "the data port of job $PAIR did not close the connection of the PE of job $EXPORTER"
  exporter_id=$(kn get streamsjob "$EXPORTER" -o jsonpath='{.spec.id}')
  pair_id=$(kn get streamsjob "$PAIR" -o jsonpath='{.spec.id}')
  wait_for "the sink of job $PAIR to log the refusal" 60 job_printed "$PAIR" \
    "Refusing a TLS connection on input port .*its certificate is of job $exporter_id, and this input port of job $pair_id imports no stream"
  job_printed_line "$PAIR" 'IE pair seq=[0-9]+' || fail "job $PAIR stopped"
  echo "job $PAIR: the PE of job $EXPORTER (its certificate, of the installation's CA, names job $exporter_id) made the TLS handshake with its sink's data port $svc:$port (the server's certificate verified), and the port closed the connection (it imports no stream), logging why" | tee -a "$SUMMARY"
  check_deleted_job_revoked "$pod"
}

# A TLS client in the PE container $1 (of job EXPORTER) to the importer's
# data port, with the files of $SAVED there: the output of openssl s_client.
# It sends nothing (data the server never reads would make its close a reset,
# which the client may see before the server's alert), and waits for the
# server (-ign_eof: -brief alone ends at the end of its input, before a TLS 1.3
# server's refusal of its certificate arrives), which refuses it at once or
# closes once the connection handshake's deadline (5 s) has passed.
saved_cert_probe() {
  local svc port
  read -r svc port <<< "$(data_port "$IMPORTER")"
  [ -n "$svc" ] && [ -n "$port" ] || fail "no data port of job $IMPORTER"
  # shellcheck disable=SC2016
  kn exec "$1" -c pe -- bash -c '
d=${STREAMS_DATA_TLS_DIR:-/etc/streams/data-tls}
o=$(timeout 20 openssl s_client -connect "$1" -tls1_3 \
  -cert "$2/tls.crt" -key "$2/tls.key" -CAfile "$d/ca.crt" -verify_return_error -brief -ign_eof < /dev/null 2>&1)
echo "$o" | tail -n 12
' probe "$svc.$NAMESPACE:$port" "$SAVED" 2>&1 || true
}

saved_cert_revoked() {
  grep -q "certificate revoked" <<< "$(saved_cert_probe "$1")"
}

# The certificate of job PAIR is in the CRL that the controller publishes.
pair_serial_listed() {
  local crl
  crl=$(kn get configmap "$RELEASE-data-plane-crl" -o jsonpath='{.data.ca\.crl}' \
    | openssl crl -noout -text 2> /dev/null) || return 1
  grep -qi "Serial Number: *$PAIR_SERIAL" <<< "$crl"
}

pair_secret_gone() {
  [ -z "$(kn get secret "$PAIR_SECRET" -o name --ignore-not-found)" ]
}

# Job PAIR deleted, the PE of job EXPORTER ($1) that has a copy of its
# certificate and key is refused by the importer's data port (an import port
# accepts a PE of any job of the installation): its certificate revoked.
check_deleted_job_revoked() {
  local pod=$1 pair_pod out before
  log "Revocation: job $PAIR deleted, its certificate is refused by the importer's data port"
  pair_pod=$(pe_pod_of "$PAIR")
  SAVED=/tmp/revoked-$PAIR
  PAIR_SECRET=$(data_tls_secret "$PAIR")
  # The copy: through this shell's pipe, never a file of the host, an argument or a log.
  kn exec "$pod" -c pe -- bash -c "umask 077; mkdir -p $SAVED"
  for f in tls.crt tls.key; do
    kn exec "$pair_pod" -c pe -- cat "/etc/streams/data-tls/$f" \
      | kn exec -i "$pod" -c pe -- bash -c "umask 077; cat > $SAVED/$f"
  done
  PAIR_SERIAL=$(kn exec "$pod" -c pe -- openssl x509 -in "$SAVED/tls.crt" -noout -serial | sed 's/^serial=//')
  [ -n "$PAIR_SERIAL" ] || fail "no copy of the certificate of job $PAIR"
  out=$(saved_cert_probe "$pod")
  echo "$out"
  grep -q "^CONNECTION ESTABLISHED" <<< "$out" && ! grep -q "certificate revoked" <<< "$out" \
    || fail "the importer's data port did not accept the certificate of job $PAIR before the job was deleted: $out"
  kn delete streamsjob "$PAIR" --wait=true --timeout "${TIMEOUT}s"
  before=$SECONDS
  wait_for "the CRL to list the certificate of job $PAIR ($PAIR_SERIAL)" "$TIMEOUT" pair_serial_listed
  wait_for "the secret of job $PAIR to be deleted (the garbage collector)" "$TIMEOUT" pair_secret_gone
  wait_for "the importer's data port to refuse the certificate of job $PAIR" "$TIMEOUT" saved_cert_revoked "$pod"
  out=$(saved_cert_probe "$pod")
  echo "$out"
  wait_for "the importer to log the refusal" 60 job_printed "$IMPORTER" \
    "Refusing a TLS connection on input port .*certificate revoked"
  kn exec "$pod" -c pe -- rm -rf "$SAVED"
  echo "revocation: job $PAIR deleted, its certificate ($PAIR_SERIAL) in the published CRL, and refused by the importer's data port (alert certificate revoked) $((SECONDS - before)) s later, where it was accepted before; its secret deleted by the garbage collector" | tee -a "$SUMMARY"
}

# tls.dataPlane.admissionPolicy: only the controller writes the data plane's
# secrets and the CRLs' config map (the garbage collector deletes them).
check_admission_policy() {
  local policy as secret out
  log "The admission policy of the data plane's secrets"
  policy=$NAMESPACE-$RELEASE-data-plane-secrets
  k get validatingadmissionpolicy "$policy" > /dev/null || fail "no ValidatingAdmissionPolicy $policy"
  k get validatingadmissionpolicybinding "$policy" > /dev/null || fail "no binding $policy"
  # A service account that RBAC lets write the namespace's secrets and config maps.
  kn create serviceaccount intruder
  kn create role intruder --verb=get,list,create,update,patch,delete --resource=secrets,configmaps
  kn create rolebinding intruder --role=intruder --serviceaccount="$NAMESPACE:intruder"
  as=--as=system:serviceaccount:$NAMESPACE:intruder
  secret=$(data_tls_secret "$IMPORTER")
  refused() {
    local what=$1 out
    shift
    if out=$(kn "$as" "$@" 2>&1); then
      fail "the service account intruder could $what: $out"
    fi
    grep -q "denied request" <<< "$out" || fail "$what: not refused by the policy: $out"
  }
  refused "create a secret of the jobs' type" create secret generic forged \
    --type=streams.ibm.com/data-tls --from-literal=tls.crt=forged
  refused "update the secret of job $IMPORTER" annotate secret "$secret" forged=yes
  refused "delete the secret of job $IMPORTER" delete secret "$secret"
  refused "update the CRLs' config map" annotate configmap "$RELEASE-data-plane-crl" forged=yes
  # Refused by the policy before the API server sees that the name is taken.
  refused "create the CRLs' config map" create configmap "$RELEASE-data-plane-crl" \
    --from-literal=ca.crl=forged
  refused "delete the CA's secret" delete secret "$RELEASE-data-plane-ca"
  # The cluster's admin too (a ValidatingAdmissionPolicy applies to everyone).
  if out=$(kn delete secret "$RELEASE-data-plane-ca" 2>&1); then
    fail "the cluster's admin could delete the data-plane CA's secret"
  fi
  grep -q "denied request" <<< "$out" || fail "the admin's delete: not refused by the policy: $out"
  # Other secrets: as RBAC says.
  kn "$as" create secret generic unrelated --from-literal=x=y > /dev/null \
    || fail "the policy refused a secret of another type"
  kn "$as" delete secret unrelated > /dev/null
  [ -n "$(kn get secret "$secret" -o name)" ] || fail "the secret of job $IMPORTER is gone"
  check_policy_garbage_collector
  echo "admission policy $policy: the service account intruder (RBAC: secrets and config maps) was refused creating a secret of the jobs' type, updating and deleting job $IMPORTER's secret, creating and updating the CRLs' config map, deleting the CA's secret (the cluster's admin too), and allowed another secret; the garbage collector may take a data-plane secret's owner references off and delete it, not change it otherwise; the controller issued every job's certificate under it" | tee -a "$SUMMARY"
}

# What the garbage collector does to a dependent: its owner references taken
# off (the owner deleted with --cascade=orphan), and its deletion; nothing
# else. A secret of the jobs' type (no key in it) that the controller's service
# account makes, owned by a config map; the garbage collector's service account
# impersonated, as kube-controller-manager runs it (kind sets
# --use-service-account-credentials).
check_policy_garbage_collector() {
  local controller gc uid out
  controller=--as=system:serviceaccount:$NAMESPACE:$(kn get deployment "$RELEASE" -o jsonpath='{.spec.template.spec.serviceAccountName}')
  gc=--as=system:serviceaccount:kube-system:generic-garbage-collector
  kn create configmap policy-probe-owner --from-literal=probe=yes > /dev/null
  uid=$(kn get configmap policy-probe-owner -o jsonpath='{.metadata.uid}')
  kn "$controller" create -f - > /dev/null <<EOF || fail "the controller's service account could not create a data-plane secret"
apiVersion: v1
kind: Secret
metadata:
  name: policy-probe
  ownerReferences:
    - apiVersion: v1
      kind: ConfigMap
      name: policy-probe-owner
      uid: $uid
type: streams.ibm.com/data-tls
data:
  probe: $(printf probe | base64)
EOF
  if out=$(kn "$gc" label secret policy-probe forged=yes 2>&1); then
    fail "the garbage collector could label a data-plane secret: $out"
  fi
  grep -q "denied request" <<< "$out" || fail "the garbage collector's label: not refused by the policy: $out"
  if out=$(kn "$gc" patch secret policy-probe -p '{"data":{"probe":"Zm9yZ2Vk"}}' 2>&1); then
    fail "the garbage collector could change a data-plane secret's data: $out"
  fi
  grep -q "denied request" <<< "$out" || fail "the garbage collector's data: not refused by the policy: $out"
  out=$(kn "$gc" patch secret policy-probe --type=json \
    -p '[{"op":"remove","path":"/metadata/ownerReferences"}]' 2>&1) \
    || fail "the garbage collector could not take a data-plane secret's owner references off: $out"
  [ -z "$(kn get secret policy-probe -o jsonpath='{.metadata.ownerReferences}')" ] \
    || fail "the data-plane secret still has owner references"
  out=$(kn "$gc" delete secret policy-probe 2>&1) \
    || fail "the garbage collector could not delete a data-plane secret: $out"
  kn delete configmap policy-probe-owner > /dev/null
}

pe_pod_of() {
  kn get pods -l "$(job_selector "$1")" --field-selector=status.phase=Running \
    -o jsonpath='{.items[0].metadata.name}'
}

pe_id_of() {
  kn get streamspes -l "streams.ibm.com/job=$1" -o jsonpath='{.items[0].spec.id}'
}

# Requests from the PE of job $1 about its own job and about job $2, with the
# token of its PE container ("Bearer $STREAMS_API_TOKEN", expanded there).
job_scope_requests() {
  local own=$1 other=$2 own_pe other_pe other_id
  own_pe=$(pe_id_of "$own")
  other_pe=$(pe_id_of "$other")
  other_id=$(kn get streamsjob "$other" -o jsonpath='{.spec.id}')
  # shellcheck disable=SC2016
  pe_requests "$(pe_pod_of "$own")" "
A='Bearer '\$STREAMS_API_TOKEN
req own GET /api/state/job/$own/pe/$own_pe/connectivity \"\$A\"
req own-subscriptions GET /api/subscriptions/job/$own/pe/$own_pe \"\$A\"
req other-name GET /api/state/job/by-id/$other_id/name \"\$A\"
req other GET /api/state/job/$other/pe/$other_pe/connectivity \"\$A\"
req other-subscriptions GET /api/subscriptions/job/$other/pe/$other_pe \"\$A\"
TYPE=text/plain req other-filter PUT /api/subscriptions/job/$other/pe/$other_pe/import/0/filter \"\$A\" 'seq > 10'
req instance GET /api/state \"\$A\"
req width PUT /api/state/job/$own/pr/none/width \"\$A\" 2
" "HOST=streams-api.$NAMESPACE"
}

# The refusals of the PE paths that job_scope_requests asks for, from job $1
# about job $2: exactly what the controller logs for them.
expected_refusals() {
  local own=$1 other=$2 pe
  pe=$(pe_id_of "$other")
  printf 'Refused (GET /api/state/job/%s/pe/%s/connectivity|GET /api/subscriptions/job/%s/pe/%s|PUT /api/subscriptions/job/%s/pe/%s/import/0/filter): the token of job %s, on a path of job %s' \
    "$other" "$pe" "$other" "$pe" "$other" "$pe" "$own" "$other"
}

check_job_scope() {
  local out line imports_before imports_after pair own other expected logs n
  log "Each job's token reaches its own job only: requests from the PEs with their job's token"
  job_tokens_on || fail "job tokens are off"
  imports_before=$(kn get streamsimports -o jsonpath='{range .items[*]}{.metadata.name} {.spec.streams}{"\n"}{end}')
  expected="($(expected_refusals "$EXPORTER" "$IMPORTER"))|($(expected_refusals "$IMPORTER" "$EXPORTER"))"
  for pair in "$EXPORTER $IMPORTER" "$IMPORTER $EXPORTER"; do
    read -r own other <<< "$pair"
    out=$(job_scope_requests "$own" "$other")
    echo "$out" | sed "s/^/$own: /"
    grep -qE '^own: 200 .*"Full"' <<< "$out" || fail "the PE of $own could not read its own connectivity"
    grep -qE '^own-subscriptions: 200 ' <<< "$out" || fail "the PE of $own could not read its own subscriptions"
    grep -qE "^other-name: 200 .*$other" <<< "$out" || fail "the PE of $own could not read the name of job $other"
    for line in other other-subscriptions other-filter instance width; do
      grep -qE "^$line: 403 " <<< "$out" || fail "the PE of $own was not refused ($line) with 403"
    done
    printf '%s: its own connectivity and subscriptions 200, the name of job %s 200; job %s'"'"'s connectivity, subscriptions and import filter 403, the instance state 403, a width change 403\n' \
      "$own" "$other" "$other" | tee -a "$SUMMARY"
  done
  imports_after=$(kn get streamsimports -o jsonpath='{range .items[*]}{.metadata.name} {.spec.streams}{"\n"}{end}')
  [ "$imports_before" = "$imports_after" ] || fail "a refused request changed an import:
$imports_before
$imports_after"
  # The controller logged these refusals, and they are its only refusals of
  # PE paths: from here on, check_no_pe_refused leaves exactly these out (the
  # check before this one had no exception).
  logs=$(kn logs "deployment/$RELEASE" -c controller --tail=-1 2>&1) || fail "cannot read the controller log"
  n=$(grep -cE "$expected" <<< "$logs" || true)
  [ "$n" -eq 6 ] || fail "the controller logged $n refusals of the requests across jobs, not 6"
  REFUSALS_EXPECTED=$expected
  check_no_pe_refused
  # The PEs still connect, and the importer still prints the exporter's tuples.
  local n
  n=$(imported_records | wc -l)
  MIN_TUPLES=$((n + 10)) wait_for "the importer to print more tuples" "$TIMEOUT" imported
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
  if [ "$DATA_TLS" = true ]; then
    SAB_PAIR=$(bundle Pair "$SAB_PAIR")
  fi
  create_cluster
  install_chart
  upload "$SAB_EXPORTER" e2e.importexport.Exporter.sab
  upload "$SAB_IMPORTER" e2e.importexport.Importer.sab
  if [ "$DATA_TLS" = true ]; then
    upload "$SAB_PAIR" e2e.importexport.Pair.sab
  fi
  run_jobs
  check_controller_log
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
    if [ "$DATA_TLS" = true ] && [ "$DATA_TLS_POLICY" = true ]; then
      [ -z "$(k get validatingadmissionpolicy -o name | grep data-plane-secrets || true)" ] \
        || fail "helm uninstall left the admission policy"
      echo "helm uninstall: done, the admission policy removed" | tee -a "$SUMMARY"
    fi
  fi
}

main "$@"
