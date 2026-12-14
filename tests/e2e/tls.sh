#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of TLS inside the cluster: the upgrade of a release
# without TLS, and the renewal of the certificate. The application and job
# are kind.sh's (two PEs, the bundle in the bundle repository, which has no
# persistent volume).
#
# 1. Installs the chart with tls.enabled=false (plain HTTP and plain Redis,
#    as releases before TLS), stores the bundle, runs the job: its PEs fetch
#    the bundle with redis-cli and call the API in clear; the API answers
#    plain HTTP and the repository plain Redis (kind.sh's checks without TLS).
# 2. Upgrades the release to the chart's defaults, TLS on, with no other
#    step: the chart makes the CA (in its own secret, which no pod mounts)
#    and the certificate, the controller pod is replaced; the API and the
#    repository now refuse plain HTTP and plain Redis. As KUBERNETES.md says,
#    the bundle is stored again (the repository restarted empty) and the job
#    is submitted again: its new PEs fetch the bundle over TLS (the
#    certificate verified, host name included), call the APIs with HTTPS,
#    report full connectivity, and the controller refuses none of their
#    requests. What the PEs of the previous controller did meanwhile is in
#    the summary.
# 3. kind.sh's checks with TLS: plain HTTP and Redis refused; another CA,
#    and names outside the certificate, refused by every client (openssl,
#    redis-cli, the PEs' bundle fetch); no private key in a resource but its
#    secret, in an environment, arguments or a log; the PE pods mount ca.crt
#    alone; an upgrade keeps the certificate, the CA and the controller pod.
# 4. Renewal: marks the certificate due (its secret's annotation
#    streams.ibm.com/tls-renew-after, the time a template compares with
#    now) and upgrades: the chart issues a new certificate with the same CA,
#    and the controller pod stays. Within RELOAD_TIMEOUT seconds the API and
#    the repository serve the new certificate, without a restart (the
#    controller had the repository read its files again); the job's PEs keep
#    running and connected, and the PEs of a second job fetch their bundle
#    over TLS and run.
#
# Usage: tests/e2e/tls.sh
#
# Needs what kind.sh needs, and openssl and curl on the host.
#
# Environment: as kind.sh (RUNTIME_IMAGE, SAB, CLUSTER (default
# osstreams-e2e-tls), KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY, ARTIFACTS
# (default build/e2e/tls), KEEP, TIMEOUT, MIN_TUPLES), and
#   RELOAD_TIMEOUT  seconds for the servers to serve a renewed certificate
#                   (default 300: the kubelet updates secret volumes within a
#                   minute or two)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export CLUSTER=${CLUSTER:-osstreams-e2e-tls}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/tls}

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

RELOAD_TIMEOUT=${RELOAD_TIMEOUT:-300}
SUMMARY=$ARTIFACTS/tls-summary.txt
JOB2=e2e-renewed

report() {
  echo "$*" | tee -a "$SUMMARY"
}

controller_uid() {
  kn get pods -l app.kubernetes.io/component=controller \
    -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{.metadata.uid}}{{"\n"}}{{end}}{{end}}' \
    | head -n 1
}

controller_ready() {
  [ "$(kn get pods -l app.kubernetes.io/component=controller \
    -o jsonpath='{.items[*].status.containerStatuses[*].ready}')" = "true true" ]
}

sink_count() {
  kn logs -l "app=streams,svc=pe,streams.ibm.com/job=$1" -c pe --tail=-1 2> /dev/null \
    | grep -cE "$SINK_PATTERN" || true
}

# Submits the job of kind.sh as $1 and waits for its 2 PEs to run, pass
# tuples and report full connectivity.
submit() {
  local job=$1
  log "Submitting job $job"
  sed "s/^  name: e2e\$/  name: $job/" "$JOB_MANIFEST" | kn apply -f -
  JOB=$job PE_SELECTOR="app=streams,svc=pe,streams.ibm.com/job=$job" \
    wait_for "job $job to be submitted" "$TIMEOUT" job_submitted
  JOB=$job PE_SELECTOR="app=streams,svc=pe,streams.ibm.com/job=$job" \
    wait_for "2 running PE pods of $job" "$TIMEOUT" pes_running 2
  JOB=$job PE_SELECTOR="app=streams,svc=pe,streams.ibm.com/job=$job" \
    wait_for "$MIN_TUPLES tuples of $job" "$TIMEOUT" tuples_printed
  JOB=$job wait_for "the PEs of $job to report full connectivity" "$TIMEOUT" pes_fully_connected
}

# The serial number of the certificate that the service streams-api serves
# on port $1, read through kubectl port-forward with openssl, trusting the
# release's CA and checking the name streams-api.<namespace>.
served_serial() {
  local target=$1 out pid port serial="" _
  out=$(mktemp)
  k -n "$NAMESPACE" port-forward service/streams-api ":$target" > "$out" 2>&1 &
  pid=$!
  for _ in $(seq 1 100); do
    port=$(sed -n 's/^Forwarding from 127\.0\.0\.1:\([0-9]*\) .*/\1/p' "$out" | head -n 1)
    [ -n "$port" ] && break
    kill -0 "$pid" 2> /dev/null || break
    sleep 0.2
  done
  if [ -n "$port" ]; then
    serial=$(openssl s_client -connect "127.0.0.1:$port" -servername "streams-api.$NAMESPACE" \
      -verify_hostname "streams-api.$NAMESPACE" -verify_return_error -CAfile "$(tls_ca_file)" \
      < /dev/null 2> /dev/null | openssl x509 -noout -serial 2> /dev/null | sed 's/^serial=//') || true
  fi
  kill "$pid" 2> /dev/null || true
  wait "$pid" 2> /dev/null || true
  rm -f "$out"
  echo "$serial"
}

# The serial number of the certificate of the release's TLS secret.
secret_serial() {
  kn get secret "$(tls_secret)" -o jsonpath='{.data.tls\.crt}' | base64 -d \
    | openssl x509 -noout -serial | sed 's/^serial=//'
}

serves_secret_certificate() {
  local want
  want=$(secret_serial)
  [ "$(served_serial 10000)" = "$want" ] && [ "$(served_serial 6379)" = "$want" ]
}

# 1. A release without TLS.
without_tls() {
  log "1. Installing the chart without TLS (tls.enabled=false)"
  CHART_SET="tls.enabled=false${CHART_SET:+ $CHART_SET}" install_chart
  [ -z "$(tls_secret)" ] || fail "the controller has a TLS secret with tls.enabled=false"
  [ -z "$(kn get secrets -o name | grep -E "/$RELEASE-tls(-ca)?\$" || true)" ] \
    || fail "the chart made TLS secrets with tls.enabled=false"
  upload_bundle
  check_repository_auth
  check_api_auth
  submit "$JOB"
  OLD_PES=$(kn get pods -l "$PE_SELECTOR" -o jsonpath='{.items[*].metadata.name}')
  report "1. without TLS: the repository and the API answer in clear (NOAUTH, 401, 200 with the token); job $JOB runs, PEs $OLD_PES fully connected"
}

# 2. The upgrade to TLS, then the job submitted again.
upgrade_to_tls() {
  local uid count before after running
  uid=$(controller_uid)
  before=$(sink_count "$JOB")
  log "2. Upgrading the release to TLS (the chart's defaults)"
  helm_upgrade
  [ "$(tls_secret)" = "$RELEASE-tls" ] || fail "the controller has no TLS secret after the upgrade"
  kn get secret "$RELEASE-tls-ca" > /dev/null || fail "no secret $RELEASE-tls-ca"
  [ "$(kn get secret "$RELEASE-tls" -o jsonpath='{.type}')" = kubernetes.io/tls ] \
    || fail "the secret $RELEASE-tls is not of type kubernetes.io/tls"
  wait_for "the new controller pod to be ready" "$TIMEOUT" controller_ready
  [ "$(controller_uid)" != "$uid" ] || fail "the upgrade to TLS kept the controller pod"
  # The PEs of the previous controller: their data plane, and their pods.
  sleep 30
  after=$(sink_count "$JOB")
  running=$(kn get pods -l "$PE_SELECTOR" --field-selector=status.phase=Running -o name | wc -l)
  report "2. upgraded: secrets $RELEASE-tls and $RELEASE-tls-ca made, controller pod replaced; 30 s later $running PE pods of the previous controller run, the sink printed $((after - before)) tuples meanwhile"
  log "2. As KUBERNETES.md says: the bundle stored again, the job submitted again"
  kn delete streamsjob "$JOB" --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  count=$(repository_cli HLEN apps)
  [ "$count" = 0 ] || echo "the repository kept $count bundles"
  upload_bundle
  submit "$JOB"
  check_no_pe_refused
  # The bootstrap fetched the bundle over TLS, with the certificate verified.
  local pod fetched=0
  for pod in $(kn get pods -l "$PE_SELECTOR" -o name); do
    grep -q "streams-k8s-bundle-fetch: fetched $SAB_NAME .* over TLS (certificate verified)" \
      <<< "$(kn logs "$pod" -c pe --tail=-1)" && fetched=$((fetched + 1))
  done
  [ "$fetched" -eq 2 ] || fail "$fetched of 2 PEs fetched the bundle over TLS"
  report "2. job $JOB submitted again: both PEs fetched the bundle over TLS (certificate verified), report full connectivity through HTTPS, no request refused"
}

# 3. kind.sh's checks with TLS.
checks_with_tls() {
  log "3. The checks with TLS"
  check_repository_auth
  check_api_auth
  check_password_hidden
  check_upgrade_keeps_password
  report "3. with TLS: plain HTTP and plain Redis refused; another CA and names outside the certificate refused (openssl, redis-cli, streams-k8s-bundle-fetch); PE pods mount ca.crt alone; no private key in a resource, environment, arguments or log; an upgrade keeps the certificate, the CA and the controller pod"
}

# 4. A renewal.
renewal() {
  local uid ca_before ca_secret_before old new before connected
  uid=$(controller_uid)
  ca_before=$(kn get secret "$RELEASE-tls" -o jsonpath='{.data.ca\.crt}')
  ca_secret_before=$(kn get secret "$RELEASE-tls-ca" -o jsonpath='{.data}' | sha256sum)
  old=$(secret_serial)
  [ "$(served_serial 10000)" = "$old" ] || fail "the API does not serve the certificate of the secret"
  [ "$(served_serial 6379)" = "$old" ] || fail "the repository does not serve the certificate of the secret"
  log "4. Marking the certificate $old due, and upgrading"
  kn annotate secret "$RELEASE-tls" --overwrite streams.ibm.com/tls-renew-after=0
  # Helm 4 applies on the server: the annotation is kubectl's now.
  local force=()
  if grep -q -- --force-conflicts <<< "$("$HELM" upgrade --help 2> /dev/null)"; then
    force=(--force-conflicts)
  fi
  helm_upgrade "${force[@]}"
  new=$(secret_serial)
  [ "$new" != "$old" ] || fail "helm upgrade did not renew a certificate that was due"
  [ "$(kn get secret "$RELEASE-tls" -o jsonpath='{.data.ca\.crt}')" = "$ca_before" ] \
    || fail "the renewal changed the CA's certificate"
  [ "$(kn get secret "$RELEASE-tls-ca" -o jsonpath='{.data}' | sha256sum)" = "$ca_secret_before" ] \
    || fail "the renewal changed the CA's secret"
  [ "$(kn get secret "$RELEASE-tls" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/tls-renew-after}')" -gt "$(date +%s)" ] \
    || fail "the renewed certificate is due at once"
  before=$SECONDS
  wait_for "the API and the repository to serve the renewed certificate $new" "$RELOAD_TIMEOUT" \
    serves_secret_certificate
  [ "$(controller_uid)" = "$uid" ] || fail "the renewal replaced the controller pod"
  kn logs "deployment/$RELEASE" -c controller --tail=-1 | grep -E "read its TLS certificate again" \
    || fail "the controller did not have the repository read its certificate again"
  report "4. renewal: certificate $old -> $new, same CA, controller pod kept; the API and the repository served the new one $((SECONDS - before)) s after the upgrade"
  # The job's PEs, and a second job.
  connected=$(JOB=$JOB pes_fully_connected && echo yes || echo no)
  [ "$connected" = yes ] || fail "the PEs of $JOB are no longer fully connected"
  before=$(sink_count "$JOB")
  sleep 10
  [ "$(sink_count "$JOB")" -gt "$before" ] || fail "the sink of $JOB stopped after the renewal"
  submit "$JOB2"
  local pod fetched=0
  for pod in $(kn get pods -l "app=streams,svc=pe,streams.ibm.com/job=$JOB2" -o name); do
    grep -q "streams-k8s-bundle-fetch: fetched $SAB_NAME .* over TLS (certificate verified)" \
      <<< "$(kn logs "$pod" -c pe --tail=-1)" && fetched=$((fetched + 1))
  done
  [ "$fetched" -eq 2 ] || fail "$fetched of 2 PEs of $JOB2 fetched the bundle over TLS"
  check_no_pe_refused
  report "4. after the renewal: the PEs of $JOB still connected and passing tuples; the PEs of $JOB2 fetched the bundle over TLS and run, fully connected"
}

main() {
  mkdir -p "$ARTIFACTS"
  : > "$SUMMARY"
  trap cleanup EXIT
  for tool in docker "$KIND" "$KUBECTL" "$HELM" openssl curl; do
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
  check_password_hidden
  check_controller_log
  kn logs "deployment/$RELEASE" -c controller --tail=-1 > "$ARTIFACTS/controller.log" 2>&1 || true
  kn logs -l "app=streams,svc=pe" -c pe --tail=-1 --prefix > "$ARTIFACTS/pe-logs.txt" 2>&1 || true
  log "Deleting the jobs"
  kn delete streamsjob "$JOB" "$JOB2" --wait=true --timeout "${TIMEOUT}s"
  if [ "$KEEP" != 1 ]; then
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
  log "Summary"
  cat "$SUMMARY"
}

main "$@"
