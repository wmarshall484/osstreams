#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of OSStreams on Kubernetes: creates a kind cluster, loads the
# locally built runtime image, installs the Helm chart, submits a small SPL
# application (tests/e2e/app) and checks that its processing elements run and
# pass tuples to each other. Then deletes the job and checks that the
# controller removes its pods. On failure it prints and saves diagnostics.
#
# The bundle repository wants a password: a pod of the namespace without it
# must be refused (NOAUTH), an upgrade of the release must keep it, and it
# must appear in no pod spec, job, event or log. The controller must not log
# a "Jedis connection exception" (it waits for the repository at start).
#
# Usage: tests/e2e/kind.sh
#
# Needs docker, kind, kubectl and helm on PATH (or KIND, KUBECTL, HELM), the
# runtime image (make runtime-image-build) and, unless SAB is given, a build
# of the install tree and the builder image to compile the application with
# sc (make platform runtime).
#
# Environment:
#   RUNTIME_IMAGE  image of the controller and the PEs
#                  (default docker.io/openstreams/streams-runtime:7.<arch>.release)
#   SAB            prebuilt bundle of e2e::Main; built with sc into
#                  build/e2e/app when empty
#   CLUSTER        kind cluster name (default osstreams-e2e); an existing
#                  cluster of that name is reused, and then kept
#   KIND_NODE_IMAGE  kind node image (default: kind's)
#   NAMESPACE      namespace of the release (default streams)
#   POD_SECURITY   Pod Security Standard enforced on the namespace
#                  (default restricted; empty: none)
#   ARTIFACTS      diagnostics and logs (default build/e2e)
#   KEEP=1         keep the cluster (and the release) at the end
#   TIMEOUT        seconds to wait for each step (default 300)
#   MIN_TUPLES     tuples the sink must print (default 20)
#   CHART_SET      extra values for the chart, blank-separated key=value
#                  (helm --set each)
#
# Another application (tests/e2e/python.sh) sets, with SAB:
#   JOB            job name, as in the manifest (default e2e)
#   JOB_MANIFEST   the Job resource (default tests/e2e/manifests/job.yaml)
#   SAB_NAME       bundle name in the repository, as in the manifest
#                  (default e2e.Main.sab)
#   SINK_PATTERN   extended regular expression of a line the sink prints
#                  per tuple (default ^E2E received tuple)
# or, for another SPL application that sc compiles (tests/e2e/parallel.sh):
#   APP_DIR        its sources (default tests/e2e/app)
#   MAIN_COMPOSITE its main composite (default e2e::Main)
#   APP_OUT        where it is compiled (default build/e2e/app)
#
# Sourced, it only defines its functions and settings: tests/e2e/oci.sh runs
# the steps itself, with the bundle in an OCI registry.
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
KIND=${KIND:-kind}
KUBECTL=${KUBECTL:-kubectl}
HELM=${HELM:-helm}
RUNTIME_IMAGE=${RUNTIME_IMAGE:-docker.io/openstreams/streams-runtime:7.$(uname -m).release}
SAB=${SAB:+$(realpath -m "$SAB")}
CLUSTER=${CLUSTER:-osstreams-e2e}
KIND_NODE_IMAGE=${KIND_NODE_IMAGE:-}
NAMESPACE=${NAMESPACE:-streams}
POD_SECURITY=${POD_SECURITY-restricted}
ARTIFACTS=$(realpath -m "${ARTIFACTS:-$ROOT/build/e2e}")
KEEP=${KEEP:-0}
TIMEOUT=${TIMEOUT:-300}
MIN_TUPLES=${MIN_TUPLES:-20}
CHART_SET=${CHART_SET:-}

RELEASE=osstreams
JOB=${JOB:-e2e}
JOB_MANIFEST=$(realpath -m "${JOB_MANIFEST:-$ROOT/tests/e2e/manifests/job.yaml}")
SAB_NAME=${SAB_NAME:-e2e.Main.sab}
SINK_PATTERN=${SINK_PATTERN:-^E2E received tuple}
APP_DIR=$(realpath -m "${APP_DIR:-$ROOT/tests/e2e/app}")
MAIN_COMPOSITE=${MAIN_COMPOSITE:-e2e::Main}
APP_OUT=$(realpath -m "${APP_OUT:-$ROOT/build/e2e/app}")
PE_SELECTOR="app=streams,svc=pe,streams.ibm.com/job=$JOB"
CREATED_CLUSTER=0

log() { printf '\n=== [%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { printf '\nFAIL: %s\n' "$*" >&2; exit 1; }
k() { "$KUBECTL" --context "kind-$CLUSTER" "$@"; }
kn() { k -n "$NAMESPACE" "$@"; }

# Wait until a command succeeds: wait_for DESCRIPTION SECONDS COMMAND...
wait_for() {
  local what=$1 secs=$2
  shift 2
  local end=$((SECONDS + secs))
  until "$@" > /dev/null 2>&1; do
    if [ "$SECONDS" -ge "$end" ]; then
      fail "timed out after ${secs}s waiting for $what"
    fi
    sleep 3
  done
}

diagnostics() {
  local dir=$ARTIFACTS/diagnostics
  mkdir -p "$dir"
  log "Diagnostics (saved in $dir)"
  if ! k version > /dev/null 2>&1; then
    echo "cluster unreachable"
    return
  fi
  k get nodes -o wide > "$dir/nodes.txt" 2>&1 || true
  kn get all,configmaps,streamsjobs,streamspes,streamshostpools,streamsprs,streamsimports,streamsexports,streamscrs,streamscros \
    -o wide > "$dir/resources.txt" 2>&1 || true
  kn get streamsjobs,streamspes,streamsprs -o yaml > "$dir/streams-resources.yaml" 2>&1 || true
  kn get horizontalpodautoscalers -o yaml > "$dir/hpas.yaml" 2>&1 || true
  kn describe pods > "$dir/pods-describe.txt" 2>&1 || true
  kn get events --sort-by=.lastTimestamp > "$dir/events.txt" 2>&1 || true
  k get events -A --sort-by=.lastTimestamp > "$dir/events-all.txt" 2>&1 || true
  local pod c
  for pod in $(kn get pods -o name 2> /dev/null); do
    for c in $(kn get "$pod" -o jsonpath='{.spec.containers[*].name}' 2> /dev/null); do
      kn logs "$pod" -c "$c" > "$dir/logs-${pod#pod/}-$c.txt" 2>&1 || true
      kn logs "$pod" -c "$c" --previous > "$dir/logs-${pod#pod/}-$c-previous.txt" 2> /dev/null \
        || rm -f "$dir/logs-${pod#pod/}-$c-previous.txt"
    done
  done
  "$KIND" export logs "$dir/kind" --name "$CLUSTER" > /dev/null 2>&1 || true
  echo "--- resources"
  cat "$dir/resources.txt"
  echo "--- events"
  tail -n 40 "$dir/events.txt"
  local f
  for f in "$dir"/logs-*.txt; do
    [ -e "$f" ] || continue
    echo "--- $(basename "$f") (last 40 lines)"
    tail -n 40 "$f"
  done
}

cleanup() {
  local rc=$?
  set +e
  if [ "$rc" -ne 0 ]; then
    diagnostics
  fi
  if [ "$KEEP" = 1 ] || [ "$CREATED_CLUSTER" = 0 ]; then
    log "Keeping cluster $CLUSTER (kubectl --context kind-$CLUSTER -n $NAMESPACE ...)"
  else
    log "Deleting cluster $CLUSTER"
    "$KIND" delete cluster --name "$CLUSTER"
  fi
  if [ "$rc" -eq 0 ]; then
    log "PASS"
  else
    printf '\nE2E FAILED (exit %s); diagnostics in %s\n' "$rc" "$ARTIFACTS/diagnostics" >&2
  fi
  exit "$rc"
}

build_sab() {
  if [ -n "$SAB" ]; then
    [ -f "$SAB" ] || fail "SAB=$SAB does not exist"
    return
  fi
  local install
  install=$(find "$ROOT/build/install/Streams" -mindepth 1 -maxdepth 1 -type d 2> /dev/null | head -n 1)
  [ -n "$install" ] || fail "no install tree in build/install; run make platform runtime, or set SAB"
  log "Compiling the application with sc (install tree $install)"
  # Under the source tree: the builder container only sees that. sc writes
  # toolkit.xml next to the application, so it compiles a copy.
  local out=$APP_OUT
  rm -rf "$out"
  mkdir -p "$out"
  cp -R "$APP_DIR" "$out/src"
  make -C "$ROOT" --no-print-directory shell CMD="set -e; \
    export STREAMS_INSTALL=$install PATH=$install/bin:\$PATH; \
    cd $out/src; \
    sc -M $MAIN_COMPOSITE -a -j 2 --output-directory $out/output --data-directory $out/data \
      > $out/sc.log 2>&1 || { tail -n 50 $out/sc.log; exit 1; }"
  SAB=$out/output/$SAB_NAME
  [ -f "$SAB" ] || fail "sc did not produce $SAB"
}

create_cluster() {
  if grep -qx "$CLUSTER" < <("$KIND" get clusters 2> /dev/null); then
    log "Reusing kind cluster $CLUSTER"
    return
  fi
  log "Creating kind cluster $CLUSTER"
  local config=$ARTIFACTS/kind-config.yaml
  {
    echo "kind: Cluster"
    echo "apiVersion: kind.x-k8s.io/v1alpha4"
    echo "nodes:"
    echo "  - role: control-plane"
    # Recent kubelets refuse to start on cgroup v1 unless told otherwise.
    if [ ! -f /sys/fs/cgroup/cgroup.controllers ]; then
      echo "kubeadmConfigPatches:"
      echo "  - |"
      echo "    kind: KubeletConfiguration"
      echo "    failCgroupV1: false"
    fi
    # Some sandboxed hosts do not let even privileged containers lower their
    # oom_score_adj, which runc does for every pod: containerd must not ask.
    if ! docker run --rm --privileged --user 0 --entrypoint /bin/sh "$RUNTIME_IMAGE" \
        -c 'echo -999 > /proc/self/oom_score_adj' > /dev/null 2>&1; then
      echo "containerdConfigPatches:"
      echo "  - |-"
      echo "    [plugins.\"io.containerd.grpc.v1.cri\"]"
      echo "      restrict_oom_score_adj = true"
    fi
  } > "$config"
  cat "$config"
  local args=(create cluster --name "$CLUSTER" --config "$config" --wait 180s)
  if [ -n "$KIND_NODE_IMAGE" ]; then
    args+=(--image "$KIND_NODE_IMAGE")
  fi
  CREATED_CLUSTER=1
  "$KIND" "${args[@]}"
  k get nodes -o wide
}

install_chart() {
  log "Loading $RUNTIME_IMAGE into the cluster"
  "$KIND" load docker-image "$RUNTIME_IMAGE" --name "$CLUSTER"

  log "Installing the chart in namespace $NAMESPACE"
  k create namespace "$NAMESPACE" --dry-run=client -o yaml | k apply -f -
  if [ -n "$POD_SECURITY" ]; then
    k label namespace "$NAMESPACE" --overwrite \
      "pod-security.kubernetes.io/enforce=$POD_SECURITY" \
      "pod-security.kubernetes.io/warn=$POD_SECURITY"
  fi
  helm_upgrade
  kn get all
}

# helm upgrade --install of the release, with the runtime image and CHART_SET.
helm_upgrade() {
  # registry/repository:tag
  local ref=$RUNTIME_IMAGE registry repository tag
  tag=${ref##*:}
  ref=${ref%:*}
  registry=${ref%%/*}
  repository=${ref#*/}

  local extra=() sets=() kv
  read -r -a sets <<< "$CHART_SET"
  for kv in "${sets[@]}"; do
    extra+=(--set "$kv")
  done

  "$HELM" --kube-context "kind-$CLUSTER" upgrade --install "$RELEASE" \
    "$ROOT/deploy/helm/osstreams" --namespace "$NAMESPACE" \
    --set image.registry="$registry" \
    --set image.repository="$repository" \
    --set image.tag="$tag" \
    --set controller.logLevel=DEBUG \
    "${extra[@]}" \
    --wait --timeout "${TIMEOUT}s"
}

# The redis-cli of the repository container has the password (REDISCLI_AUTH).
upload_bundle() {
  log "Uploading $(basename "$SAB") ($(stat -c %s "$SAB") bytes) to the bundle repository as $SAB_NAME"
  kn exec -i "deployment/$RELEASE" -c repository -- redis-cli -x HSET apps "$SAB_NAME" < "$SAB"
  local stored
  stored=$(kn exec "deployment/$RELEASE" -c repository -- redis-cli HSTRLEN apps "$SAB_NAME")
  [ "$stored" = "$(stat -c %s "$SAB")" ] || fail "repository holds $stored bytes of $SAB_NAME"
}

# The secret of the bundle repository's password, as the controller has it.
repository_secret() {
  kn get deployment "$RELEASE" \
    -o jsonpath='{.spec.template.spec.containers[?(@.name=="controller")].env[?(@.name=="STREAMS_REPOSITORY_SECRET")].value}'
}

# The password, base64-encoded as in the secret.
repository_password_base64() {
  kn get secret "$(repository_secret)" -o jsonpath='{.data.password}'
}

pod_completed() {
  case "$(kn get pod "$1" -o jsonpath='{.status.phase}')" in
    Succeeded | Failed) return 0 ;;
    *) return 1 ;;
  esac
}

# A pod of the namespace without the password (redis-cli without
# REDISCLI_AUTH sends no AUTH) must be refused every command, and must not
# have stored anything.
check_repository_auth() {
  local pod=e2e-repository-noauth host=streams-api.$NAMESPACE out refused
  log "Checking that the bundle repository refuses a client without the password"
  kn delete pod "$pod" --ignore-not-found --wait=true > /dev/null
  kn apply -f - << YAML
apiVersion: v1
kind: Pod
metadata:
  name: $pod
spec:
  restartPolicy: Never
  automountServiceAccountToken: false
  securityContext:
    runAsNonRoot: true
    runAsUser: 2098
    runAsGroup: 2015
    seccompProfile:
      type: RuntimeDefault
  containers:
    - name: redis-cli
      image: $RUNTIME_IMAGE
      imagePullPolicy: IfNotPresent
      command:
        - sh
        - -c
        - |
          echo "PING: \$(redis-cli -h $host PING 2>&1)"
          echo "HGET: \$(redis-cli -h $host HGET apps $SAB_NAME 2>&1 | head -c 100)"
          echo "HSET: \$(redis-cli -h $host HSET apps e2e-intruder.sab x 2>&1)"
      securityContext:
        allowPrivilegeEscalation: false
        capabilities:
          drop: ["ALL"]
YAML
  wait_for "pod $pod to complete" "$TIMEOUT" pod_completed "$pod"
  out=$(kn logs "$pod")
  echo "$out"
  kn delete pod "$pod" --wait=false > /dev/null
  refused=$(grep -c ': NOAUTH Authentication required' <<< "$out" || true)
  [ "$refused" -eq 3 ] || fail "the bundle repository answered a client without the password"
  [ "$(kn exec "deployment/$RELEASE" -c repository -- redis-cli HEXISTS apps e2e-intruder.sab)" = 0 ] \
    || fail "a client without the password stored a bundle"
}

# An upgrade of the release keeps the password, and so the controller pod.
check_upgrade_keeps_password() {
  local before after uid
  log "Upgrading the release: the bundle repository's password must stay"
  before=$(repository_password_base64)
  uid=$(kn get pods -l app.kubernetes.io/component=controller -o jsonpath='{.items[0].metadata.uid}')
  helm_upgrade
  after=$(repository_password_base64)
  [ -n "$before" ] && [ "$before" = "$after" ] || fail "helm upgrade changed the bundle repository's password"
  [ "$(kn get pods -l app.kubernetes.io/component=controller -o jsonpath='{.items[0].metadata.uid}')" = "$uid" ] \
    || fail "helm upgrade replaced the controller pod"
  echo "password in secret $(repository_secret) unchanged, controller pod $uid kept"
}

# The PE pods get the password from the repository's secret, and the password
# appears in no resource of the namespace (but its secret) and in no log.
check_password_hidden() {
  local secret encoded password refs pod c found
  log "Checking that the bundle repository's password does not leak"
  secret=$(repository_secret)
  encoded=$(repository_password_base64)
  password=$(base64 -d <<< "$encoded")
  [ -n "$password" ] || fail "no password in secret $secret"
  refs=$(kn get pods -l "$PE_SELECTOR" \
    -o jsonpath='{range .items[*]}{.spec.containers[0].env[?(@.name=="REDISCLI_AUTH")].valueFrom.secretKeyRef.name}{"\n"}{end}' \
    | sort -u)
  [ "$refs" = "$secret" ] || fail "the PE pods do not get REDISCLI_AUTH from secret $secret: $refs"
  found=$({
    kn get deployments,replicasets,pods,services,configmaps,events,streamsjobs,streamspes,streamshostpools,streamsprs -o yaml
    for pod in $(kn get pods -o name); do
      for c in $(kn get "$pod" -o jsonpath='{.spec.containers[*].name}'); do
        kn logs "$pod" -c "$c" --tail=-1 2>&1 || true
      done
    done
  } | grep -cF -e "$password" -e "$encoded" || true)
  [ "$found" -eq 0 ] || fail "the bundle repository's password appears in $found lines of resources or logs"
  echo "PE pods get REDISCLI_AUTH from secret $secret; the password is in no resource or log"
}

# The controller waited for the bundle repository when it started instead of
# failing to connect to it.
check_controller_log() {
  local logs n
  logs=$(kn logs "deployment/$RELEASE" -c controller --tail=-1 2>&1) || fail "cannot read the controller log"
  grep -E "The bundle repository .* (answers|does not answer)" <<< "$logs" || true
  n=$(grep -c "Jedis connection exception" <<< "$logs" || true)
  grep -m 5 "Jedis connection exception" <<< "$logs" || true
  [ "$n" -eq 0 ] || fail "$n lines of the controller log mention a Jedis connection exception"
}

job_submitted() {
  [ "$(kn get streamsjob "$JOB" -o jsonpath='{.spec.status}')" = Submitted ]
}

# Exactly $1 PE pods, all running.
pes_running() {
  local total running
  total=$(kn get pods -l "$PE_SELECTOR" -o name | wc -l)
  running=$(kn get pods -l "$PE_SELECTOR" --field-selector=status.phase=Running -o name | wc -l)
  [ "$total" -eq "$1" ] && [ "$running" -eq "$1" ]
}

tuples_printed() {
  [ "$(kn logs -l "$PE_SELECTOR" -c pe --tail=-1 2> /dev/null | grep -cE "$SINK_PATTERN")" -ge "$MIN_TUPLES" ]
}

# Sum of a counter over the PE pods, read through the API server's pod proxy.
pe_metric_sum() {
  local metric=$1 pod sum=0 v
  for pod in $(kn get pods -l "$PE_SELECTOR" -o jsonpath='{.items[*].metadata.name}'); do
    v=$(k get --raw "/api/v1/namespaces/$NAMESPACE/pods/$pod:9696/proxy/metrics" 2> /dev/null \
      | awk -v m="$metric" '$1 ~ "^"m"({|$)" { s += $2 } END { printf "%d", s }')
    sum=$((sum + ${v:-0}))
  done
  echo "$sum"
}

# True once the PEs' input ports have processed a tuple.
tuples_crossed() {
  [ "$(pe_metric_sum pe_input_n_tuples_processed)" -gt 0 ]
}

run_job() {
  log "Submitting job $JOB"
  kn apply -f "$JOB_MANIFEST"
  wait_for "job $JOB to be submitted" "$TIMEOUT" job_submitted
  kn get streamsjobs,streamspes -o wide

  log "Waiting for the 2 processing elements to run"
  wait_for "2 running PE pods" "$TIMEOUT" pes_running 2
  kn get pods -o wide

  log "Waiting for the sink to print $MIN_TUPLES tuples"
  wait_for "$MIN_TUPLES tuples" "$TIMEOUT" tuples_printed
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 | grep -E "$SINK_PATTERN" | tail -n 5

  # The PEs refresh their metrics every 5 seconds (K8SMetricsThread), and
  # the sink can print its tuples sooner: wait for the counter.
  local submitted processed
  wait_for "the PE metrics to count a tuple that crossed from one PE to the other" \
    "$TIMEOUT" tuples_crossed
  submitted=$(pe_metric_sum pe_output_n_tuples_submitted)
  processed=$(pe_metric_sum pe_input_n_tuples_processed)
  echo "PE metrics: pe_output_n_tuples_submitted=$submitted pe_input_n_tuples_processed=$processed"
  [ "$processed" -gt 0 ] || fail "no tuple crossed from one PE to the other (pe_input_n_tuples_processed=0)"
  check_password_hidden
  # Keep the evidence.
  mkdir -p "$ARTIFACTS"
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 --prefix > "$ARTIFACTS/pe-logs.txt" 2>&1 || true

  log "Deleting job $JOB"
  kn delete streamsjob "$JOB" --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  [ -z "$(kn get streamspes -o name)" ] || fail "processing elements left after the job was deleted"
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
  check_repository_auth
  check_upgrade_keeps_password
  run_job
  check_controller_log
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
