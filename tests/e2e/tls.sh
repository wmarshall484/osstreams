#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of TLS inside the cluster, with a running job that has
# consistent regions (consistent.sh's: 6 PEs, a periodic and an
# operator-driven region, checkpoints on a persistent volume claim, the
# bundle repository on a persistent volume): TLS turned on and off by
# upgrades, a renewal and a rotation of the CA, and the job keeps running
# through all of it, never submitted again.
#
# 1. Installs the chart with tls.enabled=false (plain HTTP and plain Redis),
#    stores the bundle, runs the job (consistent.sh's step 1): both regions
#    checkpoint, the sinks print every tuple once in a consistent state. The
#    PE pods and the consistent region operator's deployment have the TLS
#    stamp "off" (annotation streams.ibm.com/tls).
# 2. Upgrades the release to the chart's defaults, TLS on, with no other
#    step: the chart makes the CA (in its own secret, which no pod mounts)
#    and two certificates (the controller's, the operators'); the controller
#    pod is replaced and the new controller replaces the operator's
#    deployment (stamp "on:<its secret>", its own service account) and
#    launches every PE again (stamp "on", a TlsRelaunch event each, no
#    failure counted). The job is the same (its UID, generation 0); the
#    regions reset and checkpoint again; every PE fetched the bundle over
#    TLS (certificate verified) and reports full connectivity through HTTPS;
#    the sinks' tuples stay consistent; the operator's API answers HTTPS
#    only (consistent.sh's API checks).
# 3. kind.sh's checks with TLS: plain HTTP and Redis refused; another CA,
#    and names outside the certificate, refused by every client (openssl,
#    redis-cli, the PEs' bundle fetch); no private key in a resource but its
#    secret, in an environment, arguments or a log; the PE pods mount the CA
#    bundle (a config map) and no secret; an upgrade keeps the
#    certificates, the CA and the controller pod.
# 4. Renewal: marks both certificates due (their secrets' annotation
#    streams.ibm.com/tls-renew-after) and upgrades: new certificates of the
#    same CA, the controller pod kept. Within RELOAD_TIMEOUT seconds the API,
#    the repository and the operator serve them, without a restart; no PE
#    is launched again, the regions keep checkpointing. A PE whose pod is
#    deleted fetches the bundle over TLS and runs.
# 5. Rotation of the CA: deletes the CA's secret and upgrades: a new CA,
#    new certificates, the previous CA kept in ca.crt (and in the CA's
#    secret, previous.crt). The controller publishes both CAs to the PEs
#    (the config map streams-tls-ca-bundle) at once, and the servers keep
#    the certificates of the previous CA for tls.caSwitchDelaySeconds
#    (CA_SWITCH_DELAY), then serve the new ones (the repository reloaded by
#    the controller over loopback). Throughout: the controller pod, the
#    repository container (no restart, ready) and every PE pod stay; the
#    PEs stay connected, the regions checkpoint after the switch, the sinks
#    go on; the controller's Redis client never fails. A PE whose pod is
#    deleted after the switch fetches the bundle (the new CA) and runs.
# 6. Upgrades with tls.dataPlane.enabled=true (the connections between
#    PEs: until then in clear), certificates valid 10 minutes and renewed
#    8 minutes before they expire, and the admission policy that lets only
#    the controller write the data plane's secrets
#    (tls.dataPlane.admissionPolicy): the controller makes the data-plane CA
#    (its secret, which no pod mounts), its CRL (a config map every PE
#    mounts) and the job's certificate (a secret the job owns), and launches
#    every PE again with it (stamp
#    "on:<the secret's name>", a DataTlsRelaunch event each, no failure
#    counted). The job is the same, the regions reset and checkpoint, the
#    sinks stay consistent: the PEs that ran in clear and those with TLS
#    refused each other meanwhile, and connected once both ends matched.
# 7. kind.sh's checks of the data plane: the job's secret and certificate,
#    the mounts, a data port that refuses plain clients, TLS clients without
#    a certificate, TLS 1.2 and another CA's certificate; no key leaks.
# 8. Renewal and rotation of the data plane, in place, under the admission
#    policy: the job's certificate is issued again in its secret (same UID)
#    while every PE pod stays, and the one it replaced is in the CRL after
#    the switch delay; then deleting the CA's secret is refused (the policy),
#    and an upgrade with a new tls.dataPlane.caRotation rotates the CA: a new
#    CA, trusted at once with the previous one in the job's ca.crt, issues
#    the job's certificate after the switch delay (DATA_SWITCH_DELAY); no PE
#    pod is replaced, the regions checkpoint, and a PE whose pod is deleted
#    after each step connects again with the new certificate.
# 9. Upgrades with tls.dataPlane.enabled=false: every PE launched again
#    (stamp "off"), the job goes on.
# 10. Upgrades with tls.enabled=false: the controller pod is replaced, the
#    operator's deployment and every PE are launched again with the stamp
#    "off", the config map of the CA bundle is deleted, the job goes on
#    (regions checkpoint, full connectivity through plain HTTP).
#
# The steps are in $ARTIFACTS/tls-summary.txt; the logs of the controllers,
# the operator and the PEs in $ARTIFACTS. The logs must not mention
# NullPointerException or IllegalStateException, and no API may have
# refused a request of a PE.
#
# Usage: tests/e2e/tls.sh
#
# Needs what consistent.sh needs, and openssl on the host.
#
# Environment: as consistent.sh (RUNTIME_IMAGE, SAB (the bundle of
# tests/e2e/consistent), CLUSTER (default osstreams-e2e-tls),
# KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY, ARTIFACTS (default
# build/e2e/tls), KEEP, TIMEOUT, MIN_TUPLES), and
#   KUBELET_SYNC_FREQUENCY  the kubelet's syncFrequency (default 10s; the
#                    kubelet's own is 1m): a changed secret or config map
#                    reaches the volumes of the pods within it, plus the
#                    kubelet's cache (a watch)
#   RELOAD_TIMEOUT   seconds for the servers to serve a renewed certificate
#                    (default 300; with the default sync frequency, the
#                    kubelet updates secret volumes within 10-20 seconds,
#                    with its own within a minute or two)
#   CA_SWITCH_DELAY  tls.caSwitchDelaySeconds (default 90; the chart's is
#                    300, for the kubelet's own sync frequency: a server of
#                    the operators may see its new files a sync before the
#                    controller publishes their CA, which the PEs read a sync
#                    later)
#   DATA_SWITCH_DELAY  tls.dataPlane.caSwitchDelaySeconds (default 60: the
#                    kubelet updates the PEs' ca.crt within a sync, and the
#                    PEs read it again within 10 seconds)
#
# Its three waits that the controller times (the two switch delays and the
# data-plane certificate's renewal) and the kubelet's sync frequency are
# shorter than the chart's defaults, in the same proportions, so that it runs
# in about 12 minutes instead of 20; the checks are the same.
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export CLUSTER=${CLUSTER:-osstreams-e2e-tls}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/tls}
export KUBELET_SYNC_FREQUENCY=${KUBELET_SYNC_FREQUENCY:-10s}
CA_SWITCH_DELAY=${CA_SWITCH_DELAY:-90}
DATA_SWITCH_DELAY=${DATA_SWITCH_DELAY:-60}
export CHART_SET="${CHART_SET:+$CHART_SET }tls.caSwitchDelaySeconds=$CA_SWITCH_DELAY"
CHART_SET+=" tls.dataPlane.certDuration=10m tls.dataPlane.renewBefore=8m"
CHART_SET+=" tls.dataPlane.caSwitchDelaySeconds=$DATA_SWITCH_DELAY"
# The connections between PEs in clear until step 6; then with the admission
# policy of the data plane's secrets.
export DATA_TLS=false
export DATA_TLS_POLICY=true

# shellcheck source=tests/e2e/consistent.sh
source "$ROOT/tests/e2e/consistent.sh"

RELOAD_TIMEOUT=${RELOAD_TIMEOUT:-300}
SUMMARY=$ARTIFACTS/tls-summary.txt
OPERATOR_ACCOUNT=$RELEASE-consistent-region-operator
# The TLS stamp of a pod or deployment (the annotation streams.ibm.com/tls).
STAMP='{.metadata.annotations.streams\.ibm\.com/tls}'

controller_uid() {
  kn get pods -l "$CONTROLLER_SELECTOR" \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.uid}}{{"\n"}}{{end}}{{end}}' \
    | sed -n 1p
}

controller_ready() {
  [ "$(kn get pods -l "$CONTROLLER_SELECTOR" \
    -o jsonpath='{.items[*].status.containerStatuses[*].ready}')" = "true true" ]
}

# The restarts of the repository container, and whether it is ready.
repository_status() {
  kn get pods -l "$CONTROLLER_SELECTOR" \
    -o jsonpath='{.items[0].status.containerStatuses[?(@.name=="repository")].restartCount} {.items[0].status.containerStatuses[?(@.name=="repository")].ready}'
}

# The names of the PE pods of the job, sorted.
pe_pod_names() {
  kn get pods -l "$PE_SELECTOR" \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.name}}{{"\n"}}{{end}}{{end}}' | sort
}

# Every PE of the job runs its current launch in a pod whose TLS stamp is $1.
pes_run_with_tls() {
  local id pod
  for id in $(kn get streamspes -l "$JOB_SELECTOR" -o jsonpath='{.items[*].spec.id}'); do
    pe_launched "$id" "$(launch_count "$id")" || return 1
    pod=$(pe_pod "$id")
    [ "$(kn get pod "$pod" -o jsonpath="$STAMP")" = "$1" ] || return 1
  done
}

# Every PE was launched again since the launch counts $1 (pe_launch_counts).
pes_launched_since() {
  local id count old
  while read -r id count; do
    old=$(awk -v id="$id" '$1 == id { print $2 }' <<< "$1")
    [ -n "$old" ] && [ "$count" -gt "$old" ] || return 1
  done < <(pe_launch_counts)
}

# The consistent region operator's deployment has the TLS stamp $1, and its
# available pod too.
operator_runs_with_tls() {
  local pod
  [ "$(kn get deployment "$CRO" -o jsonpath="$STAMP")" = "$1" ] || return 1
  cro_available || return 1
  pod=$(cro_pod)
  [ -n "$pod" ] && [ "$(kn get pod "$pod" -o jsonpath="$STAMP")" = "$1" ] \
    && [ "$(kn get pod "$pod" -o jsonpath='{.status.containerStatuses[0].ready}')" = true ]
}

# The highest sequence number that sink $1 printed in its current pod.
sink_last() {
  local out
  out=$(sink_output "$1" 2> /dev/null) || {
    echo -1
    return
  }
  awk 'BEGIN { max = -1 } { for (i = 3; i <= NF; i++) { split($i, kv, "="); if (kv[1] == "seq" && kv[2] + 0 > max) max = kv[2] + 0 } } END { print max }' <<< "$out"
}

sink_past() {
  [ "$(sink_last "$1")" -gt "$2" ]
}

# What sink $1 printed in its current pod, which a launch may have started
# from a checkpoint: every tuple consistent with the state of its region
# (count = seq + 1; sum = seq * (seq + 1) / 2 where there is a sum), no gap
# (every number at most one past the highest before it). SINK_RESULT says
# what it found.
check_sink_since_launch() {
  local sink=$1 stats lines first last
  sink_output "$sink" > "$ARTIFACTS/sink-$sink.txt" 2>&1 || true
  stats=$(awk '
    {
      split("", v)
      for (i = 3; i <= NF; i++) { split($i, kv, "="); v[kv[1]] = kv[2] }
      seq = v["seq"] + 0; count = v["count"] + 0
      if (count != seq + 1 || (("sum" in v) && v["sum"] + 0 != seq * (seq + 1) / 2)) {
        printf "line %d: an inconsistent state: %s\n", NR, $0; bad = 1; exit
      }
      if (NR == 1) { first = seq; last = seq }
      else if (seq > last + 1) { printf "line %d: a gap after %d: %s\n", NR, last, $0; bad = 1; exit }
      if (seq > last) last = seq
      n++
    }
    END { if (!bad) print n, first, last }' "$ARTIFACTS/sink-$sink.txt")
  if [ -z "$stats" ] || grep -q "^line" <<< "$stats"; then
    fail "the output of $sink: ${stats:-nothing} (see $ARTIFACTS/sink-$sink.txt)"
  fi
  read -r lines first last <<< "$stats"
  SINK_RESULT="$sink: $lines tuples since its launch, seq $first..$last without a gap, every tuple consistent"
}

# Every PE pod of the job fetched the bundle over TLS, the certificate
# verified: prints their number.
pes_fetched_over_tls() {
  local pod fetched=0 pods
  pods=$(kn get pods -l "$PE_SELECTOR" -o name)
  for pod in $pods; do
    grep -q "streams-k8s-bundle-fetch: fetched $SAB_NAME .* over TLS (certificate verified)" \
      <<< "$(kn logs "$pod" -c pe --tail=-1)" && fetched=$((fetched + 1))
  done
  [ "$fetched" -eq "$(wc -w <<< "$pods")" ] || fail "$fetched of $(wc -w <<< "$pods") PE pods fetched the bundle over TLS"
  echo "$fetched"
}

# The serial number of the certificate that service $1 serves on port $2,
# read through kubectl port-forward with openssl, trusting the CA bundle
# that the PEs trust and checking the name $3.
served_serial() {
  local service=$1 target=$2 name=$3 out pid port="" serial="" _
  out=$(mktemp)
  k -n "$NAMESPACE" port-forward "service/$service" ":$target" > "$out" 2>&1 &
  pid=$!
  for _ in $(seq 1 100); do
    port=$(sed -n 's/^Forwarding from 127\.0\.0\.1:\([0-9]*\) .*/\1/p' "$out" | sed -n 1p)
    [ -n "$port" ] && break
    kill -0 "$pid" 2> /dev/null || break
    sleep 0.2
  done
  if [ -n "$port" ]; then
    serial=$(openssl s_client -connect "127.0.0.1:$port" -servername "$name" \
      -verify_hostname "$name" -verify_return_error -CAfile "$(tls_ca_file)" \
      < /dev/null 2> /dev/null | openssl x509 -noout -serial 2> /dev/null | sed 's/^serial=//') || true
  fi
  kill "$pid" 2> /dev/null || true
  wait "$pid" 2> /dev/null || true
  rm -f "$out"
  echo "$serial"
}

api_serial() { served_serial streams-api 10000 "streams-api.$NAMESPACE"; }
repository_serial() { served_serial streams-api 6379 "streams-api.$NAMESPACE"; }
operator_serial() { served_serial "$CR_API" 10000 "$CR_API.$NAMESPACE.svc"; }

# The serial number of the certificate of secret $1.
secret_serial() {
  kn get secret "$1" -o jsonpath='{.data.tls\.crt}' | base64 -d \
    | openssl x509 -noout -serial | sed 's/^serial=//'
}

# The API, the repository and the operator serve the certificates of their
# secrets.
serve_secret_certificates() {
  local want ops
  want=$(secret_serial "$(tls_secret)")
  ops=$(secret_serial "$(tls_operator_secret)")
  [ "$(api_serial)" = "$want" ] && [ "$(repository_serial)" = "$want" ] && [ "$(operator_serial)" = "$ops" ]
}

# The CA bundle of the PEs trusts the certificate of secret $1 (a file: its
# tls.crt).
bundle_trusts() {
  openssl verify -CAfile "$(tls_ca_file)" "$1" > /dev/null 2>&1
}

no_ca_bundle() {
  ! kn get configmap streams-tls-ca-bundle > /dev/null 2>&1
}

# helm upgrade, forcing the conflicts of fields that kubectl wrote (Helm 4
# applies on the server).
helm_upgrade_forced() {
  local force=()
  if grep -q -- --force-conflicts <<< "$("$HELM" upgrade --help 2> /dev/null)"; then
    force=(--force-conflicts)
  fi
  helm_upgrade "${force[@]}"
}

# The job is the one submitted in step 1: its UID, generation 0, Submitted.
check_same_job() {
  [ "$(kn get streamsjob "$JOB" -o jsonpath='{.metadata.uid}')" = "$JOB_UID" ] \
    || fail "job $JOB was submitted again"
  job_submitted || fail "job $JOB is not Submitted"
  [ "$(kn get streamsjob "$JOB" -o jsonpath='{.spec.generationId}')" = 0 ] \
    || fail "job $JOB has generation $(kn get streamsjob "$JOB" -o jsonpath='{.spec.generationId}')"
}

# No PE counts a failure.
check_no_failures() {
  local failures
  failures=$(kn get streamspes -l "$JOB_SELECTOR" \
    -o jsonpath='{range .items[*]}{.metadata.name} {.spec.consecutiveFailures}{"\n"}{end}' | grep -vE ' 0*$' || true)
  [ -z "$failures" ] || fail "PEs counted failures: $failures"
}

# Delete the pod of the PE of operator $1 in region $2 (sink $3): the PE is
# launched again, fetches the bundle over TLS, the region resets and
# checkpoints. RELAUNCH_RESULT says what happened.
relaunch_pe() {
  local op=$1 region=$2 sink=$3 id pod launches reset_time max seq
  id=$(pe_of "$op")
  pod=$(pe_pod "$id")
  launches=$(launch_count "$id")
  reset_time=$(cr_field "$region" lastResetTime)
  max=$(sink_last "$sink")
  log "Deleting the pod $pod of PE $id ($op, region $region, launch $launches)"
  kn delete pod "$pod" --wait=false
  wait_for "PE $id to be launched again" "$TIMEOUT" pe_launched "$id" $((launches + 1))
  wait_for "region $region to reset" "$TIMEOUT" region_reset_after "$region" "$reset_time"
  wait_for "the sink $sink to print $MIN_TUPLES tuples past seq $max" "$TIMEOUT" sink_past "$sink" $((max + MIN_TUPLES))
  seq=$(cr_field "$region" lastCompletedSeqID)
  wait_for "region $region to checkpoint after the reset" "$TIMEOUT" region_checkpointed "$region" $((seq + 1))
  wait_for "every PE to report full connectivity" "$TIMEOUT" pes_fully_connected
  pod=$(pe_pod "$id")
  grep -q "streams-k8s-bundle-fetch: fetched $SAB_NAME .* over TLS (certificate verified)" \
    <<< "$(kn logs "$pod" -c pe --tail=-1)" || fail "the new pod $pod of PE $id did not fetch the bundle over TLS"
  RELAUNCH_RESULT="PE $id ($op): its new pod fetched the bundle over TLS (certificate verified), region $region reset and checkpointed (lastCompletedSeqID $seq -> $(cr_field "$region" lastCompletedSeqID))"
}

# Wait for the regions to checkpoint, the sinks to go on and the PEs to be
# connected, after the sinks printed up to $1 (Sink) and $2 (DrivenSink).
wait_for_progress() {
  wait_for_checkpoints
  wait_for "the sink Sink to print $MIN_TUPLES tuples past seq $1" "$TIMEOUT" sink_past Sink $(($1 + MIN_TUPLES))
  wait_for "the sink DrivenSink to print $MIN_TUPLES tuples past seq $2" "$TIMEOUT" sink_past DrivenSink $(($2 + MIN_TUPLES))
  wait_for "every PE to report full connectivity" "$TIMEOUT" pes_fully_connected
}

# 1. A release without TLS, and the job.
without_tls() {
  log "1. Installing the chart without TLS (tls.enabled=false)"
  CHART_SET="tls.enabled=false $CHART_SET" install_chart
  [ -z "$(tls_secret)" ] || fail "the controller has a TLS secret with tls.enabled=false"
  [ -z "$(kn get secrets -o name | grep -E "/$RELEASE-tls" || true)" ] \
    || fail "the chart made TLS secrets with tls.enabled=false"
  upload_bundle
  check_repository_auth
  check_api_auth
  start_log_collector
  run_job
  JOB_UID=$(kn get streamsjob "$JOB" -o jsonpath='{.metadata.uid}')
  wait_for "the PEs to have the TLS stamp off" "$TIMEOUT" pes_run_with_tls off
  wait_for "the operator to have the TLS stamp off" "$TIMEOUT" operator_runs_with_tls off
  [ "$(kn get pod "$(cro_pod)" -o jsonpath='{.spec.serviceAccountName}')" = "$OPERATOR_ACCOUNT" ] \
    || fail "the consistent region operator does not run as $OPERATOR_ACCOUNT"
  no_ca_bundle || fail "a CA bundle config map without TLS"
  report "1. without TLS: the repository and the API answer in clear (NOAUTH, 401, 200 with the token); job $JOB runs (UID $JOB_UID), PEs and operator stamped off, the operator runs as $OPERATOR_ACCOUNT"
}

# 2. The upgrade to TLS: the job goes on, its PEs and operator launched
# again with TLS.
upgrade_to_tls() {
  local uid before max_p max_d events fetched
  uid=$(controller_uid)
  before=$(pe_launch_counts)
  max_p=$(sink_last Sink)
  max_d=$(sink_last DrivenSink)
  save_controller_log
  save_cro_log
  mv "$ARTIFACTS/cro.log" "$ARTIFACTS/cro-1.log" 2> /dev/null || true
  log "2. Upgrading the release to TLS (the chart's defaults), nothing else"
  helm_upgrade
  [ "$(tls_secret)" = "$RELEASE-tls" ] || fail "the controller has no TLS secret after the upgrade"
  [ "$(tls_operator_secret)" = "$RELEASE-tls-operators" ] || fail "the operators have no TLS secret of their own"
  for secret in "$RELEASE-tls" "$RELEASE-tls-operators" "$RELEASE-tls-ca"; do
    [ "$(kn get secret "$secret" -o jsonpath='{.type}')" = kubernetes.io/tls ] \
      || fail "no secret $secret of type kubernetes.io/tls"
  done
  wait_for "the new controller pod to be ready" "$TIMEOUT" controller_ready
  [ "$(controller_uid)" != "$uid" ] || fail "the upgrade to TLS kept the controller pod"
  wait_for "the operator's deployment to be replaced with TLS" "$TIMEOUT" \
    operator_runs_with_tls "on:$RELEASE-tls-operators"
  [ "$(kn get pod "$(cro_pod)" -o jsonpath='{.spec.serviceAccountName}')" = "$OPERATOR_ACCOUNT" ] \
    || fail "the consistent region operator does not run as $OPERATOR_ACCOUNT"
  wait_for "every PE to be launched again with TLS" "$TIMEOUT" pes_run_with_tls on
  pes_launched_since "$before" || fail "not every PE was launched again: before
$before
after
$(pe_launch_counts)"
  events=$(kn get events --field-selector reason=TlsRelaunch -o name | wc -l)
  [ "$events" -ge "$PES" ] || fail "$events TlsRelaunch events for $PES PEs"
  check_same_job
  check_no_failures
  wait_for_progress "$max_p" "$max_d"
  fetched=$(pes_fetched_over_tls)
  check_no_pe_refused
  report "2. upgraded to TLS with no other step: secrets $RELEASE-tls, $RELEASE-tls-operators and $RELEASE-tls-ca made; controller pod replaced; operator deployment replaced (stamp on:$RELEASE-tls-operators); the $PES PEs launched again ($events TlsRelaunch events, no failure counted), $fetched fetched the bundle over TLS (certificate verified); job $JOB the same (UID, generation 0); $(regions_line)"
  check_sink_since_launch Sink
  report "2. $SINK_RESULT"
  check_sink_since_launch DrivenSink
  report "2. $SINK_RESULT"
  check_operator_api
}

# 3. kind.sh's checks with TLS.
checks_with_tls() {
  log "3. The checks with TLS"
  check_repository_auth
  check_api_auth
  check_password_hidden
  check_upgrade_keeps_password
  report "3. with TLS: plain HTTP and plain Redis refused; another CA and names outside the certificate refused (openssl, redis-cli, streams-k8s-bundle-fetch); PE pods mount the CA bundle and no secret, the operators their own secret; no private key in a resource, environment, arguments or log; an upgrade keeps the certificates, the CA and the controller pod"
}

# 4. A renewal of both certificates.
renewal() {
  local uid ca_before ca_secret_before old old_ops new new_ops before counts max_p max_d
  uid=$(controller_uid)
  counts=$(pe_launch_counts)
  ca_before=$(kn get secret "$RELEASE-tls" -o jsonpath='{.data.ca\.crt}')
  ca_secret_before=$(kn get secret "$RELEASE-tls-ca" -o jsonpath='{.data}' | sha256sum)
  old=$(secret_serial "$RELEASE-tls")
  old_ops=$(secret_serial "$RELEASE-tls-operators")
  serve_secret_certificates || fail "the API, the repository or the operator does not serve the certificate of its secret"
  max_p=$(sink_last Sink)
  max_d=$(sink_last DrivenSink)
  log "4. Marking the certificates $old and $old_ops due, and upgrading"
  kn annotate secret "$RELEASE-tls" --overwrite streams.ibm.com/tls-renew-after=0
  kn annotate secret "$RELEASE-tls-operators" --overwrite streams.ibm.com/tls-renew-after=0
  helm_upgrade_forced
  new=$(secret_serial "$RELEASE-tls")
  new_ops=$(secret_serial "$RELEASE-tls-operators")
  [ "$new" != "$old" ] && [ "$new_ops" != "$old_ops" ] || fail "helm upgrade did not renew the certificates that were due"
  [ "$(kn get secret "$RELEASE-tls" -o jsonpath='{.data.ca\.crt}')" = "$ca_before" ] \
    || fail "the renewal changed the CA's certificate"
  [ "$(kn get secret "$RELEASE-tls-ca" -o jsonpath='{.data}' | sha256sum)" = "$ca_secret_before" ] \
    || fail "the renewal changed the CA's secret"
  [ "$(kn get secret "$RELEASE-tls" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/tls-renew-after}')" -gt "$(date +%s)" ] \
    || fail "the renewed certificate is due at once"
  before=$SECONDS
  wait_for "the API, the repository and the operator to serve the renewed certificates $new, $new_ops" \
    "$RELOAD_TIMEOUT" serve_secret_certificates
  [ "$(controller_uid)" = "$uid" ] || fail "the renewal replaced the controller pod"
  controller_logged "read its TLS certificate again" \
    || fail "the controller did not have the repository read its certificate again"
  [ "$(pe_launch_counts)" = "$counts" ] || fail "the renewal launched PEs again"
  [ "$(cro_restarts)" = 0 ] || fail "the consistent region operator restarted"
  report "4. renewal: certificates $old -> $new and $old_ops -> $new_ops, same CA, controller pod kept; the API, the repository and the operator served the new ones $((SECONDS - before)) s after the upgrade"
  wait_for_progress "$max_p" "$max_d"
  check_no_pe_refused
  report "4. after the renewal: no PE launched again, every PE connected, both regions checkpoint; $(regions_line)"
  relaunch_pe Numbers "$REGION_P" Sink
  report "4. $RELAUNCH_RESULT"
}

# 5. A rotation of the CA.
ca_rotation() {
  local uid counts pods repository old_ca old_crt new_ca bundle until old new old_ops new_ops max_p max_d
  local before switch held certs
  uid=$(controller_uid)
  counts=$(pe_launch_counts)
  pods=$(pe_pod_names)
  repository=$(repository_status)
  old_ca=$(kn get secret "$RELEASE-tls-ca" -o jsonpath='{.data.tls\.crt}')
  old_crt=$ARTIFACTS/old-server.crt
  kn get secret "$RELEASE-tls" -o jsonpath='{.data.tls\.crt}' | base64 -d > "$old_crt"
  old=$(secret_serial "$RELEASE-tls")
  old_ops=$(secret_serial "$RELEASE-tls-operators")
  max_p=$(sink_last Sink)
  max_d=$(sink_last DrivenSink)
  log "5. Deleting the CA's secret $RELEASE-tls-ca and upgrading: a new CA"
  kn delete secret "$RELEASE-tls-ca"
  before=$SECONDS
  helm_upgrade_forced
  new_ca=$(kn get secret "$RELEASE-tls-ca" -o jsonpath='{.data.tls\.crt}')
  [ -n "$new_ca" ] && [ "$new_ca" != "$old_ca" ] || fail "no new CA"
  [ "$(kn get secret "$RELEASE-tls-ca" -o jsonpath='{.data.previous\.crt}')" = "$old_ca" ] \
    || fail "the CA's secret does not keep the previous CA"
  until=$(kn get secret "$RELEASE-tls-ca" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/tls-previous-ca-until}')
  [ "${until:-0}" -gt "$(date +%s)" ] || fail "the previous CA is not trusted for a while: ${until:-none}"
  for secret in "$RELEASE-tls" "$RELEASE-tls-operators"; do
    bundle=$(kn get secret "$secret" -o jsonpath='{.data.ca\.crt}' | base64 -d)
    [ "$bundle" = "$(printf '%s\n%s' "$(base64 -d <<< "$new_ca")" "$(base64 -d <<< "$old_ca")")" ] \
      || fail "ca.crt of $secret is not the new CA then the previous one"
    kn get secret "$secret" -o jsonpath='{.data.tls\.crt}' | base64 -d > "$ARTIFACTS/new-$secret.crt"
    openssl verify -CAfile <(base64 -d <<< "$new_ca") "$ARTIFACTS/new-$secret.crt" > /dev/null \
      || fail "the certificate of $secret is not of the new CA"
  done
  new=$(secret_serial "$RELEASE-tls")
  new_ops=$(secret_serial "$RELEASE-tls-operators")
  [ "$new" != "$old" ] && [ "$new_ops" != "$old_ops" ] || fail "the new CA issued no new certificates"
  # The PEs trust both CAs before any server switches.
  wait_for "the CA bundle of the PEs to trust the new CA" "$TIMEOUT" bundle_trusts "$ARTIFACTS/new-$RELEASE-tls.crt"
  bundle_trusts "$old_crt" || fail "the CA bundle of the PEs no longer trusts the previous CA"
  certs=$(grep -c "BEGIN CERTIFICATE" "$(tls_ca_file)")
  wait_for "the controller to see the certificate of the new CA" "$RELOAD_TIMEOUT" \
    controller_logged "The TLS certificate of the bundle repository is now .* of another CA"
  held=$((SECONDS - before))
  [ "$(api_serial)" = "$old" ] && [ "$(repository_serial)" = "$old" ] \
    || fail "the API or the repository serves the certificate of the new CA before the delay"
  report "5. rotation: new CA, certificates $old -> $new and $old_ops -> $new_ops; ca.crt has the new CA and the previous one (until $(date -u -d "@$until" +%FT%TZ)); the PEs' CA bundle ($certs certificates) trusts both; ${held} s after the upgrade the controller sees the new certificate, and the API and the repository still serve $old"
  wait_for "the API, the repository and the operator to serve the certificates of the new CA" \
    $((CA_SWITCH_DELAY + RELOAD_TIMEOUT)) serve_secret_certificates
  switch=$((SECONDS - before))
  [ "$switch" -ge "$CA_SWITCH_DELAY" ] || fail "the servers switched to the new CA after $switch s, before the delay"
  wait_for_progress "$max_p" "$max_d"
  check_no_pe_refused
  check_controller_log
  [ "$(controller_uid)" = "$uid" ] || fail "the rotation replaced the controller pod"
  [ "$(repository_status)" = "$repository" ] || fail "the repository container restarted or is not ready: $(repository_status), was $repository"
  [ "$(pe_launch_counts)" = "$counts" ] || fail "the rotation launched PEs again"
  [ "$(pe_pod_names)" = "$pods" ] || fail "the rotation replaced PE pods"
  [ "$(cro_restarts)" = 0 ] || fail "the consistent region operator restarted"
  check_no_failures
  report "5. rotation: the servers switched $switch s after the upgrade (delay ${CA_SWITCH_DELAY} s); the controller pod, the repository container (restarts and readiness: $repository) and the $PES PE pods stayed, no PE launched again, every PE connected, no request refused, no Redis client failure; $(regions_line)"
  relaunch_pe Summed "$REGION_P" Sink
  report "5. $RELAUNCH_RESULT"
}

# The data-plane TLS stamp of a pod (the annotation streams.ibm.com/data-tls).
DATA_STAMP='{.metadata.annotations.streams\.ibm\.com/data-tls}'

# Every PE of the job runs its current launch in a pod whose data-plane TLS
# stamp is $1.
pes_run_with_data_tls() {
  local id pod
  for id in $(kn get streamspes -l "$JOB_SELECTOR" -o jsonpath='{.items[*].spec.id}'); do
    pe_launched "$id" "$(launch_count "$id")" || return 1
    pod=$(pe_pod "$id")
    [ "$(kn get pod "$pod" -o jsonpath="$DATA_STAMP")" = "$1" ] || return 1
  done
}

has_data_tls_secret() {
  [ -n "$(data_tls_secret)" ]
}

# The job's data-plane certificate: serial, and the file of it ($1).
data_tls_serial() {
  kn get secret "$(data_tls_secret)" -o jsonpath='{.data.tls\.crt}' | base64 -d | openssl x509 -noout -serial
}

data_tls_serial_changed() {
  [ "$(data_tls_serial)" != "$1" ]
}

# The CRL that the controller publishes lists the serial $1 (serial=HEX).
data_tls_revoked() {
  local crl
  crl=$(kn get configmap "$RELEASE-data-plane-crl" -o jsonpath='{.data.ca\.crl}' \
    | openssl crl -noout -text 2> /dev/null) || return 1
  grep -qi "Serial Number: *${1#serial=}" <<< "$crl"
}

data_tls_ca() {
  kn get secret "$RELEASE-data-plane-ca" -o jsonpath='{.data.ca\.crt}' 2> /dev/null || true
}

data_tls_ca_changed() {
  local ca
  ca=$(data_tls_ca)
  [ -n "$ca" ] && [ "$ca" != "$1" ]
}

# The number of CA certificates the job's secret trusts.
data_tls_trusted() {
  kn get secret "$(data_tls_secret)" -o jsonpath='{.data.ca\.crt}' | base64 -d | grep -c "BEGIN CERTIFICATE"
}

data_tls_trusts() {
  [ "$(data_tls_trusted)" -eq "$1" ]
}

# The job's certificate chains to the CA of base64 PEM $1.
data_tls_cert_of() {
  openssl verify -CAfile <(base64 -d <<< "$1") \
    <(kn get secret "$(data_tls_secret)" -o jsonpath='{.data.tls\.crt}' | base64 -d) > /dev/null 2>&1
}

# 6. Data-plane TLS turned on by an upgrade.
data_tls_on_step() {
  local uid before max_p max_d events secret
  uid=$(controller_uid)
  before=$(pe_launch_counts)
  max_p=$(sink_last Sink)
  max_d=$(sink_last DrivenSink)
  wait_for "the PEs to have the data-plane TLS stamp off" "$TIMEOUT" pes_run_with_data_tls off
  save_controller_log
  log "6. Upgrading with tls.dataPlane.enabled=true"
  DATA_TLS=true helm_upgrade_forced
  data_tls_on || fail "the controller does not run with data-plane TLS"
  wait_for "the new controller pod to be ready" "$TIMEOUT" controller_ready
  [ "$(controller_uid)" != "$uid" ] || fail "the upgrade to data-plane TLS kept the controller pod"
  wait_for "job $JOB to have its data-plane TLS secret" "$TIMEOUT" has_data_tls_secret
  secret=$(data_tls_secret)
  wait_for "every PE to be launched again with data-plane TLS" "$TIMEOUT" pes_run_with_data_tls "on:$secret"
  pes_launched_since "$before" || fail "not every PE was launched again: before
$before
after
$(pe_launch_counts)"
  events=$(kn get events --field-selector reason=DataTlsRelaunch -o name | wc -l)
  [ "$events" -ge "$PES" ] || fail "$events DataTlsRelaunch events for $PES PEs"
  check_same_job
  check_no_failures
  wait_for_progress "$max_p" "$max_d"
  check_no_pe_refused
  report "6. upgraded to data-plane TLS with no other step: the CA's secret $RELEASE-data-plane-ca and the job's $(data_tls_secret) made; controller pod replaced; the $PES PEs launched again (stamp on:$secret, $events DataTlsRelaunch events, no failure counted); job $JOB the same (UID, generation 0); $(regions_line)"
  check_sink_since_launch Sink
  report "6. $SINK_RESULT"
  check_sink_since_launch DrivenSink
  report "6. $SINK_RESULT"
}

# 7. kind.sh's checks of the data plane.
data_tls_checks() {
  log "7. The checks of the data plane's TLS"
  check_data_plane_tls
  check_password_hidden
  report "7. data plane: the job's certificate (its own secret) names it and chains to the data-plane CA; its PE containers alone mount it; no pod mounts the CA's secret; a data port refuses plain clients, TLS without a certificate, TLS 1.2 and another CA's certificate; no data-plane key in a resource, environment, arguments or log"
}

# 8. Renewal and rotation of the data plane, in place.
data_tls_renewal_rotation() {
  local counts pods secret secret_uid serial before max_p max_d old_ca new_ca out since
  counts=$(pe_launch_counts)
  pods=$(pe_pod_names)
  secret=$(data_tls_secret)
  secret_uid=$(kn get secret "$secret" -o jsonpath='{.metadata.uid}')
  serial=$(data_tls_serial)
  max_p=$(sink_last Sink)
  max_d=$(sink_last DrivenSink)
  log "8. The renewal of the job's data-plane certificate $serial (valid 10 minutes, renewed 8 minutes before)"
  before=$SECONDS
  wait_for "the job's certificate to be issued again" $((TIMEOUT + 600)) data_tls_serial_changed "$serial"
  [ "$(data_tls_secret)" = "$secret" ] \
    && [ "$(kn get secret "$secret" -o jsonpath='{.metadata.uid}')" = "$secret_uid" ] \
    || fail "the renewal replaced the job's secret"
  [ "$(pe_launch_counts)" = "$counts" ] || fail "the renewal launched PEs again"
  [ "$(pe_pod_names)" = "$pods" ] || fail "the renewal replaced PE pods"
  wait_for_progress "$max_p" "$max_d"
  check_no_pe_refused
  report "8. renewal: the job's certificate $serial -> $(data_tls_serial) in its secret $secret (same UID) $((SECONDS - before)) s later; no PE pod replaced, every PE connected; $(regions_line)"
  wait_for "the CRL to list the replaced certificate $serial (after the switch delay)" \
    $((DATA_SWITCH_DELAY + TIMEOUT)) data_tls_revoked "$serial"
  report "8. renewal: the replaced certificate $serial in the published CRL $((SECONDS - before)) s after the renewal (switch delay $DATA_SWITCH_DELAY s)"
  relaunch_pe Numbers "$REGION_P" Sink
  report "8. after the renewal: $RELAUNCH_RESULT"

  counts=$(pe_launch_counts)
  pods=$(pe_pod_names)
  max_p=$(sink_last Sink)
  max_d=$(sink_last DrivenSink)
  old_ca=$(data_tls_ca)
  log "8. Deleting the data-plane CA's secret $RELEASE-data-plane-ca: refused by the admission policy"
  if out=$(kn delete secret "$RELEASE-data-plane-ca" 2>&1); then
    fail "the admission policy let the cluster's admin delete the data-plane CA's secret"
  fi
  grep -q "denied request" <<< "$out" || fail "the CA secret's deletion was not refused by the policy: $out"
  [ "$(data_tls_ca)" = "$old_ca" ] || fail "the data-plane CA changed"
  log "8. Upgrading with tls.dataPlane.caRotation: a new CA"
  # From the upgrade on: the new controller may make the CA before it is ready.
  before=$SECONDS
  CHART_SET="$CHART_SET tls.dataPlane.caRotation=e2e-step-8" DATA_TLS=true helm_upgrade_forced
  wait_for "the new controller pod to be ready" "$TIMEOUT" controller_ready
  wait_for "a new data-plane CA" "$TIMEOUT" data_tls_ca_changed "$old_ca"
  new_ca=$(data_tls_ca)
  wait_for "the job's secret to trust both CAs" "$TIMEOUT" data_tls_trusts 2
  data_tls_cert_of "$old_ca" || fail "the job's certificate is not of the previous CA before the switch delay"
  report "8. rotation: deleting the CA's secret refused by the admission policy; a new data-plane CA $((SECONDS - before)) s after the upgrade with tls.dataPlane.caRotation; the job's ca.crt trusts it and the previous one, and its certificate is of the previous CA still"
  # When the controller made the new CA (its clock: the nodes' and this host's).
  since=$(kn get secret "$RELEASE-data-plane-ca" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/data-tls-ca-since}')
  wait_for "the job's certificate of the new CA" $((DATA_SWITCH_DELAY + TIMEOUT)) data_tls_cert_of "$new_ca"
  [ $(($(date +%s) - since)) -ge "$DATA_SWITCH_DELAY" ] \
    || fail "the job's certificate of the new CA came $(($(date +%s) - since)) s after the new CA, before the delay"
  [ "$(pe_launch_counts)" = "$counts" ] || fail "the rotation launched PEs again"
  [ "$(pe_pod_names)" = "$pods" ] || fail "the rotation replaced PE pods"
  wait_for_progress "$max_p" "$max_d"
  check_no_pe_refused
  check_no_failures
  report "8. rotation: the job's certificate of the new CA $(($(date +%s) - since)) s after it (delay $DATA_SWITCH_DELAY s); no PE pod replaced, every PE connected; $(regions_line)"
  relaunch_pe Summed "$REGION_P" Sink
  report "8. after the rotation: $RELAUNCH_RESULT"
}

# 9. Data-plane TLS turned off by an upgrade.
data_tls_off_step() {
  local before max_p max_d
  before=$(pe_launch_counts)
  max_p=$(sink_last Sink)
  max_d=$(sink_last DrivenSink)
  save_controller_log
  log "9. Upgrading with tls.dataPlane.enabled=false"
  DATA_TLS=false helm_upgrade_forced
  ! data_tls_on || fail "the controller runs with data-plane TLS"
  wait_for "the new controller pod to be ready" "$TIMEOUT" controller_ready
  wait_for "every PE to be launched again without data-plane TLS" "$TIMEOUT" pes_run_with_data_tls off
  pes_launched_since "$before" || fail "not every PE was launched again"
  check_same_job
  check_no_failures
  wait_for_progress "$max_p" "$max_d"
  check_no_pe_refused
  report "9. data-plane TLS off: the $PES PEs launched again (stamp off); job $JOB the same, every PE connected; $(regions_line)"
  check_sink_since_launch Sink
  report "9. $SINK_RESULT"
}

# 10. TLS turned off by an upgrade.
tls_off() {
  local uid before max_p max_d
  uid=$(controller_uid)
  before=$(pe_launch_counts)
  max_p=$(sink_last Sink)
  max_d=$(sink_last DrivenSink)
  save_controller_log
  save_cro_log
  mv "$ARTIFACTS/cro.log" "$ARTIFACTS/cro-2.log" 2> /dev/null || true
  log "10. Upgrading with tls.enabled=false"
  CHART_SET="tls.enabled=false $CHART_SET" helm_upgrade
  [ -z "$(tls_secret)" ] || fail "the controller has a TLS secret with tls.enabled=false"
  wait_for "the new controller pod to be ready" "$TIMEOUT" controller_ready
  [ "$(controller_uid)" != "$uid" ] || fail "turning TLS off kept the controller pod"
  wait_for "the operator's deployment to be replaced without TLS" "$TIMEOUT" operator_runs_with_tls off
  wait_for "every PE to be launched again without TLS" "$TIMEOUT" pes_run_with_tls off
  pes_launched_since "$before" || fail "not every PE was launched again"
  wait_for "the config map of the CA bundle to be deleted" "$TIMEOUT" no_ca_bundle
  [ -z "$(kn get secrets -o name | grep -E "/$RELEASE-tls" || true)" ] \
    || fail "TLS secrets left with tls.enabled=false"
  check_same_job
  check_no_failures
  wait_for_progress "$max_p" "$max_d"
  check_no_pe_refused
  check_api_auth
  report "10. TLS off: controller pod replaced, operator deployment and the $PES PEs launched again (stamp off), CA bundle config map and TLS secrets deleted; job $JOB the same, every PE connected through plain HTTP; $(regions_line)"
  check_sink_since_launch Sink
  report "10. $SINK_RESULT"
}

main() {
  mkdir -p "$ARTIFACTS"
  rm -rf "$SUMMARY" "$ARTIFACTS"/controller-*.log "$ARTIFACTS"/cro*.log "$ARTIFACTS"/sink-*.txt \
    "$ARTIFACTS/pe-logs"
  : > "$SUMMARY"
  # cleanup reads the exit status first (set +e: under errexit, (exit $rc) would
  # end the trap before it).
  trap 'rc=$?; set +e; stop_log_collector; (exit $rc); cleanup' EXIT
  for tool in docker "$KIND" "$KUBECTL" "$HELM" openssl; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  build_sab
  create_cluster
  without_tls
  upgrade_to_tls
  checks_with_tls
  renewal
  ca_rotation
  data_tls_on_step
  data_tls_checks
  data_tls_renewal_rotation
  data_tls_off_step
  tls_off
  save_controller_log
  save_cro_log
  # The operators of every step.
  cat "$ARTIFACTS"/cro-[12].log >> "$ARTIFACTS/cro.log" 2> /dev/null || true
  check_logs
  log "Deleting job $JOB"
  kn delete streamsjob "$JOB" --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  if [ "$KEEP" != 1 ]; then
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
  log "Summary"
  cat "$SUMMARY"
}

main "$@"
