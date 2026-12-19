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
# The REST API wants a token: a pod of the namespace without it, or with a
# wrong one, must get 401 whatever the path; with it, 200. The PEs must reach
# full connectivity, which they report through the API, and the controller
# must refuse none of their requests. The token too must survive an upgrade
# and appear in no resource or log. Each job has a token of its own, in a
# secret it owns, which its PE pods get instead of the instance's (and its
# consistent region operator next to the instance's): no PE pod may refer to
# the instance's secret, and no job's token may appear in a resource but its
# secret, nor in a log.
# With TLS (the chart's default), the API and the repository refuse plain
# HTTP and plain Redis; a client that trusts another CA, or dials a name
# that the certificate does not have, gets nothing; the PE pods mount the CA
# bundle that the controller publishes (a config map) and no secret; only
# the controller mounts its secret, and the consistent region operators
# theirs; no private key appears in a resource but its secret, in a pod's
# environment or arguments, or in a log; an upgrade keeps the certificate
# and the CA.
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
#   KUBELET_SYNC_FREQUENCY  the kubelet's syncFrequency (default: the
#                  kubelet's, 1m), which bounds how long a changed secret or
#                  config map takes to reach the volumes of the pods that
#                  mount it (tests/e2e/tls.sh sets 10s)
#   NAMESPACE      namespace of the release (default streams)
#   POD_SECURITY   Pod Security Standard enforced on the namespace
#                  (default restricted; empty: none)
#   ARTIFACTS      diagnostics and logs (default build/e2e)
#   KEEP=1         keep the cluster (and the release) at the end
#   TIMEOUT        seconds to wait for each step (default 300)
#   MIN_TUPLES     tuples the sink must print (default 20)
#   CHART_SET      extra values for the chart, blank-separated key=value
#                  (helm --set each)
#   PE_ALLOCATOR   heap allocator every PE must preload: mimalloc (default,
#                  the runtime image's) or glibc (with
#                  CHART_SET=processingElements.allocator=glibc)
#   DATA_TLS       tls.dataPlane.enabled: true (default: the connections
#                  between PEs use TLS, checked by check_data_plane_tls) or
#                  false
#   DATA_TLS_POLICY  tls.dataPlane.admissionPolicy.enabled: false (default)
#                  or true (only the controller writes the data plane's
#                  secrets; with DATA_TLS only)
#
# Another application (tests/e2e/python.sh) sets, with SAB:
#   JOB            job name, as in the manifest (default e2e)
#   JOB_MANIFEST   the Job resource (default tests/e2e/manifests/job.yaml)
#   SAB_NAME       bundle name in the repository, as in the manifest
#                  (default e2e.Main.sab)
#   SINK_RECORD    extended regular expression of the whole record that the
#                  sink prints per tuple, without ^ or $ (tests/e2e/lib/sink.sh
#                  reads the records; default the record of tests/e2e/app)
#   PE_BUNDLE_SOURCE  where the PEs get the bundle: repository (default:
#                  redis-cli, with the repository's password) or registry
#                  (a job whose bundle comes from an OCI registry: the init
#                  container of the PE pod pulls it, and the PE container
#                  has no password); tests/e2e/oci.sh sets it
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
KUBELET_SYNC_FREQUENCY=${KUBELET_SYNC_FREQUENCY:-}
NAMESPACE=${NAMESPACE:-streams}
POD_SECURITY=${POD_SECURITY-restricted}
ARTIFACTS=$(realpath -m "${ARTIFACTS:-$ROOT/build/e2e}")
KEEP=${KEEP:-0}
TIMEOUT=${TIMEOUT:-300}
MIN_TUPLES=${MIN_TUPLES:-20}
PE_ALLOCATOR=${PE_ALLOCATOR:-mimalloc}
CHART_SET=${CHART_SET:-}
PE_BUNDLE_SOURCE=${PE_BUNDLE_SOURCE:-repository}
DATA_TLS=${DATA_TLS:-true}
DATA_TLS_POLICY=${DATA_TLS_POLICY:-false}

RELEASE=osstreams
JOB=${JOB:-e2e}
JOB_MANIFEST=$(realpath -m "${JOB_MANIFEST:-$ROOT/tests/e2e/manifests/job.yaml}")
SAB_NAME=${SAB_NAME:-e2e.Main.sab}
SINK_RECORD=${SINK_RECORD:-E2E received tuple [0-9]+ doubled=[0-9]+}
APP_DIR=$(realpath -m "${APP_DIR:-$ROOT/tests/e2e/app}")
MAIN_COMPOSITE=${MAIN_COMPOSITE:-e2e::Main}
APP_OUT=$(realpath -m "${APP_OUT:-$ROOT/build/e2e/app}")
PE_SELECTOR="app=streams,svc=pe,streams.ibm.com/job=$JOB"
CREATED_CLUSTER=0

log() { printf '\n=== [%s] %s\n' "$(date +%H:%M:%S)" "$*"; }
fail() { printf '\nFAIL: %s\n' "$*" >&2; exit 1; }

# shellcheck source=tests/e2e/lib/sink.sh
source "$ROOT/tests/e2e/lib/sink.sh"
# SINK_RECORD replaced SINK_PATTERN, a pattern matched at the start of a line.
[ -z "${SINK_PATTERN:-}" ] || fail "SINK_PATTERN is no longer read: set SINK_RECORD (tests/e2e/lib/sink.sh)"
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

# The names of the containers of a pod, its init containers first.
container_names() {
  kn get "$1" -o jsonpath='{.spec.initContainers[*].name} {.spec.containers[*].name}' 2> /dev/null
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
    for c in $(container_names "$pod"); do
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
  install=$(find "$ROOT/build/install/Streams" -mindepth 1 -maxdepth 1 -type d 2> /dev/null | sed -n 1p)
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
    if [ ! -f /sys/fs/cgroup/cgroup.controllers ] || [ -n "$KUBELET_SYNC_FREQUENCY" ]; then
      echo "kubeadmConfigPatches:"
      echo "  - |"
      echo "    kind: KubeletConfiguration"
      if [ ! -f /sys/fs/cgroup/cgroup.controllers ]; then
        echo "    failCgroupV1: false"
      fi
      if [ -n "$KUBELET_SYNC_FREQUENCY" ]; then
        echo "    syncFrequency: $KUBELET_SYNC_FREQUENCY"
      fi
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
  # shellcheck disable=SC2119
  helm_upgrade
  kn get all
}

# helm upgrade --install of the release, with the runtime image, CHART_SET
# and the arguments given (tls.sh gives some).
# shellcheck disable=SC2120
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
    --set tls.dataPlane.enabled="$DATA_TLS" \
    --set tls.dataPlane.admissionPolicy.enabled="$DATA_TLS_POLICY" \
    "${extra[@]}" "$@" \
    --wait --timeout "${TIMEOUT}s"
}

# The TLS secret of the release, as the controller has it; empty: TLS is off.
tls_secret() {
  kn get deployment "$RELEASE" \
    -o jsonpath='{.spec.template.spec.containers[?(@.name=="controller")].env[?(@.name=="STREAMS_TLS_SECRET")].value}'
}

# The options of redis-cli in the repository container for its TLS port (it
# checks the CA, not the name: it dials 127.0.0.1); none without TLS.
repository_tls_args() {
  if [ -n "$(tls_secret)" ]; then
    echo "--tls --cacert /etc/streams/tls/ca.crt"
  fi
}

# redis-cli in the repository container, which has the password (REDISCLI_AUTH)
# and the CA: repository_cli [-i] ARGS... (-i: the standard input goes to it).
repository_cli() {
  local stdin=()
  if [ "${1:-}" = -i ]; then
    stdin=(-i)
    shift
  fi
  # shellcheck disable=SC2046
  kn exec "${stdin[@]}" "deployment/$RELEASE" -c repository -- redis-cli $(repository_tls_args) "$@"
}

# The CA bundle that the PEs trust (ca.crt of the config map that the
# controller publishes, streams-tls-ca-bundle: the CAs of the release's TLS
# secrets), in a file of this host (certificates: public); prints its name.
tls_ca_file() {
  local file=$ARTIFACTS/tls-ca.crt
  mkdir -p "$ARTIFACTS"
  kn get configmap streams-tls-ca-bundle -o jsonpath='{.data.ca\.crt}' > "$file" || true
  [ -s "$file" ] || fail "no ca.crt in the config map streams-tls-ca-bundle"
  echo "$file"
}

upload_bundle() {
  log "Uploading $(basename "$SAB") ($(stat -c %s "$SAB") bytes) to the bundle repository as $SAB_NAME"
  repository_cli -i -x HSET apps "$SAB_NAME" < "$SAB"
  local stored
  stored=$(repository_cli HSTRLEN apps "$SAB_NAME")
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

# The secret of the REST API's token, as the controller has it.
api_secret() {
  kn get deployment "$RELEASE" \
    -o jsonpath='{.spec.template.spec.containers[?(@.name=="controller")].env[?(@.name=="STREAMS_API_SECRET")].value}'
}

# The token, base64-encoded as in the secret.
api_token_base64() {
  kn get secret "$(api_secret)" -o jsonpath='{.data.token}'
}

# The header file that curl reads on its standard input (-H @-), so that the
# token is on no command line: $1 is token (the secret's), wrong or none.
api_authorization() {
  case $1 in
    token) printf 'Authorization: Bearer %s\n' "$(api_token_base64 | base64 -d)" ;;
    wrong) printf 'Authorization: Bearer wrong-token\n' ;;
    none) ;;
    *) fail "api_authorization $1" ;;
  esac
}

# A request to the REST API from this host, as a user makes it: through
# kubectl port-forward to the service streams-api, with curl; with TLS, curl
# trusts the CA of the release's secret and dials the service's name (which
# --resolve sends to the forwarded port). Prints the HTTP status, and the
# body to $API_BODY if set.
#   api_request AUTH METHOD PATH [JSON BODY]   (AUTH: token, wrong or none)
api_request() {
  local auth=$1 method=$2 path=$3 body=${4:-} out pid port status _
  out=$(mktemp)
  k -n "$NAMESPACE" port-forward service/streams-api :10000 > "$out" 2>&1 &
  pid=$!
  for _ in $(seq 1 100); do
    port=$(sed -n 's/^Forwarding from 127\.0\.0\.1:\([0-9]*\) .*/\1/p' "$out" | sed -n 1p)
    [ -n "$port" ] && break
    kill -0 "$pid" 2> /dev/null || break
    sleep 0.2
  done
  if [ -z "$port" ]; then
    kill "$pid" 2> /dev/null || true
    cat "$out" >&2
    rm -f "$out"
    fail "kubectl port-forward to streams-api did not start"
  fi
  local args=(-s -o "${API_BODY:-/dev/null}" -w '%{http_code}' --noproxy '*' --max-time 30
    -H @- -X "$method")
  if [ -n "$body" ]; then
    args+=(-H 'Content-Type: application/json' --data "$body")
  fi
  local url=http://127.0.0.1:$port$path
  if [ -n "$(tls_secret)" ]; then
    local name=streams-api.$NAMESPACE
    args+=(--cacert "$(tls_ca_file)" --resolve "$name:$port:127.0.0.1")
    url=https://$name:$port$path
  fi
  status=$(api_authorization "$auth" | curl "${args[@]}" "$url") || true
  kill "$pid" 2> /dev/null || true
  wait "$pid" 2> /dev/null || true
  rm -f "$out"
  echo "$status"
}

pod_completed() {
  case "$(kn get pod "$1" -o jsonpath='{.status.phase}')" in
    Succeeded | Failed) return 0 ;;
    *) return 1 ;;
  esac
}

# The bash function req of the client pods (client_pod): req LABEL METHOD
# PATH AUTH [BODY] sends a request to $HOST:$PORT and prints "LABEL: <status>
# <challenge>| <body>"; the body's type is $TYPE (default application/json).
# With $CA (a CA file: TLS is on), HTTPS with openssl:
# the certificate must chain to $CA and name $NAME (default $HOST), or it
# prints "LABEL: tls-refused <why>" and sends nothing; PLAIN=1 sends plain
# HTTP anyway. Without an HTTP answer the status is empty. (The runtime image
# has openssl, and no HTTP client.)
# shellcheck disable=SC2016
REQ_SCRIPT='
req() {
  local label=$1 method=$2 path=$3 auth=$4 body=${5:-} proto="" status="" challenge="" line content=""
  {
    printf "%s %s HTTP/1.0\r\nHost: %s\r\nConnection: close\r\n" "$method" "$path" "$HOST"
    if [ -n "$auth" ]; then printf "Authorization: %s\r\n" "$auth"; fi
    printf "Content-Type: %s\r\nContent-Length: %s\r\n\r\n%s" "${TYPE:-application/json}" "${#body}" "$body"
  } > /tmp/request
  : > /tmp/response
  if [ -n "${CA:-}" ] && [ -z "${PLAIN:-}" ]; then
    if ! timeout 30 openssl s_client -quiet -connect "$HOST:${PORT:-10000}" \
        -servername "${NAME:-$HOST}" -verify_hostname "${NAME:-$HOST}" \
        -verify_return_error -CAfile "$CA" < /tmp/request > /tmp/response 2> /tmp/tls \
        && [ ! -s /tmp/response ]; then
      echo "$label: tls-refused $(grep -m 1 -iE "verify error|error" /tmp/tls)"
      return
    fi
  else
    if ! exec 3<> "/dev/tcp/$HOST/${PORT:-10000}"; then
      echo "$label: unreachable"
      return
    fi
    cat /tmp/request >&3
    timeout 30 cat <&3 > /tmp/response 2> /dev/null || true
    exec 3<&-
  fi
  {
    IFS=" " read -r proto status _
    while IFS= read -r line; do
      line=$(printf "%s" "$line" | tr -d "\r")
      [ -z "$line" ] && break
      case ${line,,} in
        www-authenticate:*) challenge=${line#*: } ;;
      esac
    done
    content=$(tr "\r\n" "  " | cut -c 1-500)
  } < /tmp/response
  case $proto in
    HTTP/*) ;;
    *) status="" challenge="" content="" ;;
  esac
  echo "$label: $status $challenge| $content"
}
'

# Runs a bash SCRIPT of req requests (above) in the PE container of the pod
# POD, as the PE's own process would send them: its STREAMS_API_TOKEN (the
# job's token: the script says "Bearer $STREAMS_API_TOKEN", which the
# container expands, so that no command line has the token) and, with TLS,
# its CA bundle (STREAMS_TLS_CA_FILE). Prints the results.
#   pe_requests POD SCRIPT [NAME=VALUE...]
pe_requests() {
  local pod=$1 script=$2 kv vars=""
  shift 2
  for kv in "$@"; do
    vars+="export ${kv%%=*}='${kv#*=}'
"
  done
  # shellcheck disable=SC2016
  kn exec "$pod" -c pe -- bash -c "$vars"'
if [ -n "${STREAMS_TLS_CA_FILE:-}" ]; then CA=$STREAMS_TLS_CA_FILE; fi
cd /tmp
'"$REQ_SCRIPT
$script"'
rm -f /tmp/request /tmp/response /tmp/tls'
}

# Runs a bash SCRIPT in a pod of the namespace that runs as the PEs do (the
# runtime image, uid 2098, the restricted profile), and prints its output.
# The pod has the token of the API in TOKEN; with TLS, the CA bundle (ca.crt
# of the config map streams-tls-ca-bundle, as the PE pods mount it) in the
# file $CA,
# and another CA's, of a key made there, in /tmp/other-ca.crt; plus the
# variables given (NAME=VALUE).
#   client_pod POD SCRIPT [NAME=VALUE...]
client_pod() {
  local pod=$1 script=$2 tls env="" mounts="" volumes="" kv setup=""
  shift 2
  tls=$(tls_secret)
  for kv in "$@"; do
    env+="
        - name: ${kv%%=*}
          value: \"${kv#*=}\""
  done
  if [ -n "$tls" ]; then
    env+="
        - name: CA
          value: /etc/streams/tls-ca/ca.crt"
    mounts="
      volumeMounts:
        - name: tls-ca
          mountPath: /etc/streams/tls-ca
          readOnly: true"
    volumes="
  volumes:
    - name: tls-ca
      configMap:
        name: streams-tls-ca-bundle
        items:
          - key: ca.crt
            path: ca.crt"
    setup='openssl req -x509 -newkey rsa:2048 -nodes -keyout /tmp/other-ca.key -out /tmp/other-ca.crt -subj /CN=other -days 1 > /dev/null 2>&1; rm -f /tmp/other-ca.key'
  fi
  local body="$setup
$REQ_SCRIPT
$script"
  body="          ${body//$'\n'/$'\n'          }"
  kn delete pod "$pod" --ignore-not-found --wait=true > /dev/null
  kn apply -f - > /dev/null << YAML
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
    - name: client
      image: $RUNTIME_IMAGE
      imagePullPolicy: IfNotPresent
      command:
        - bash
        - -c
        - |
$body
      env:
        - name: TOKEN
          valueFrom:
            secretKeyRef:
              name: $(api_secret)
              key: token$env
      securityContext:
        allowPrivilegeEscalation: false
        capabilities:
          drop: ["ALL"]$mounts$volumes
YAML
  wait_for "pod $pod to complete" "$TIMEOUT" pod_completed "$pod"
  kn logs "$pod"
  kn delete pod "$pod" --wait=false > /dev/null
}

# The ClusterIP of the service streams-api: a name that no certificate has.
api_service_ip() {
  kn get service streams-api -o jsonpath='{.spec.clusterIP}'
}

# A pod of the namespace without the password (redis-cli without
# REDISCLI_AUTH sends no AUTH) must be refused every command (r prints the
# last line that is not empty: redis-cli ends an error with an empty line),
# and must not
# have stored anything. With TLS: plain Redis gets no answer; redis-cli with
# another CA, and the PEs' client (streams-k8s-bundle-fetch) with another CA
# or for a name that the certificate does not have (the service's address),
# are refused before they send a command; with the CA and the name, the
# PEs' client gets to the password check (NOAUTH: it has none here).
check_repository_auth() {
  local host=streams-api.$NAMESPACE out refused script tls
  tls=$(tls_secret)
  log "Checking that the bundle repository refuses a client without the password${tls:+, plain Redis and untrusted TLS}"
  # shellcheck disable=SC2016
  script='
r() {
  local label=$1
  shift
  echo "$label: $("$@" 2>&1 | grep -v "^$" | tail -n 1 | cut -c 1-300)"
}
FETCH=/usr/local/streams/system/impl/bin/streams-k8s-bundle-fetch
if [ -n "${CA:-}" ]; then
  TLS="--tls --cacert $CA"
fi
r PING redis-cli $TLS -h "$HOST" PING
r HGET redis-cli $TLS -h "$HOST" HGET apps "$SAB_NAME"
r HSET redis-cli $TLS -h "$HOST" HSET apps e2e-intruder.sab x
if [ -n "${CA:-}" ]; then
  r plain redis-cli -h "$HOST" PING
  r plain-hset redis-cli -h "$HOST" HSET apps e2e-intruder.sab x
  r wrong-ca redis-cli --tls --cacert /tmp/other-ca.crt -h "$HOST" PING
  r fetch-wrong-ca env STREAMS_TLS_CA_FILE=/tmp/other-ca.crt $FETCH --host "$HOST" --name "$SAB_NAME" --output /tmp/b
  r fetch-wrong-name env STREAMS_TLS_CA_FILE="$CA" $FETCH --host "$HOST_IP" --name "$SAB_NAME" --output /tmp/b
  r fetch env STREAMS_TLS_CA_FILE="$CA" $FETCH --host "$HOST" --name "$SAB_NAME" --output /tmp/b
fi
'
  out=$(client_pod e2e-repository-noauth "$script" "HOST=$host" "HOST_IP=$(api_service_ip)" "SAB_NAME=$SAB_NAME")
  echo "$out"
  refused=$(grep -cE '^(PING|HGET|HSET): NOAUTH Authentication required' <<< "$out" || true)
  [ "$refused" -eq 3 ] || fail "the bundle repository answered a client without the password"
  if [ -n "$tls" ]; then
    grep -qE '^plain(-hset)?: .*(NOAUTH|PONG|integer)|^plain(-hset)?: [0-9]' <<< "$out" \
      && fail "the bundle repository answered plain Redis"
    [ "$(grep -cE '^plain(-hset)?: .+' <<< "$out")" -eq 2 ] || fail "plain Redis did not fail"
    grep -qE '^wrong-ca: .*(certificate verify failed|Could not negotiate)' <<< "$out" \
      || fail "redis-cli trusted the repository with another CA"
    grep -qE '^fetch-wrong-ca: .*fails TLS \(.*PKIX' <<< "$out" \
      || fail "the PEs' client trusted the repository with another CA"
    grep -qE "^fetch-wrong-name: .*fails TLS \\(.*$(api_service_ip)" <<< "$out" \
      || fail "the PEs' client accepted a certificate without the name it dialed"
    grep -qE '^fetch: .*NOAUTH' <<< "$out" \
      || fail "the PEs' client did not reach the repository over TLS with the CA and the name"
  fi
  [ "$(repository_cli HEXISTS apps e2e-intruder.sab)" = 0 ] \
    || fail "a client without the password stored a bundle"
}

# A pod of the namespace, without the token or with a wrong one, must get 401
# and a Bearer challenge from the REST API, whatever the path; with the token
# (from the secret, as the PEs get it), 200. With TLS: plain HTTP gets no
# HTTP answer; a client that trusts another CA, or checks a name that the
# certificate does not have, refuses the server and sends nothing.
check_api_auth() {
  local host=streams-api.$NAMESPACE out line tls
  tls=$(tls_secret)
  log "Checking that the REST API refuses a client without the token${tls:+, plain HTTP and untrusted TLS}"
  # shellcheck disable=SC2016
  out=$(client_pod e2e-api-auth '
req none GET /api/state ""
req unknown-path GET /api/no/such/path ""
req width PUT /api/state/job/e2e/pr/none/width ""
req pe GET /api/subscriptions/job/e2e-intruder/pe/0 ""
req wrong GET /api/state "Bearer wrong-token"
req basic GET /api/state "Basic dXNlcjpwYXNzd29yZA=="
req token GET /api/state "Bearer $TOKEN"
if [ -n "${CA:-}" ]; then
  PLAIN=1 req plain GET /api/state "Bearer wrong-token"
  CA=/tmp/other-ca.crt req wrong-ca GET /api/state "Bearer wrong-token"
  NAME=streams-api.wrong.svc req wrong-name GET /api/state "Bearer wrong-token"
  HOST=$HOST_IP req address GET /api/state "Bearer wrong-token"
  NAME=streams-api.$NS.svc req svc GET /api/state "Bearer $TOKEN"
fi
' "HOST=$host" "HOST_IP=$(api_service_ip)" "NS=$NAMESPACE")
  echo "$out"
  for line in none unknown-path width pe basic; do
    grep -qE "^$line: 401 Bearer realm=\"streams\"\\|" <<< "$out" \
      || fail "the REST API did not refuse a request without the token ($line)"
  done
  grep -qE '^wrong: 401 Bearer realm="streams", error="invalid_token"\|' <<< "$out" \
    || fail "the REST API did not refuse a wrong token"
  grep -qE '^token: 200 \|' <<< "$out" || fail "the REST API refused its token"
  if [ -n "$tls" ]; then
    grep -qE '^plain:  \| *$' <<< "$out" || fail "the REST API answered plain HTTP"
    for line in wrong-ca wrong-name address; do
      grep -qE "^$line: tls-refused .*(verify|error)" <<< "$out" \
        || fail "a client accepted the REST API's certificate ($line)"
    done
    grep -qE '^svc: 200 \|' <<< "$out" || fail "the certificate does not name streams-api.$NAMESPACE.svc"
  fi
}

# An upgrade of the release keeps the password and the token, and so the
# controller pod; with TLS, the certificate, its key and the CA too.
check_upgrade_keeps_password() {
  local before after token_before token_after uid tls tls_before="" tls_after=""
  log "Upgrading the release: the bundle repository's password, the REST API's token and the TLS certificate must stay"
  before=$(repository_password_base64)
  token_before=$(api_token_base64)
  tls=$(tls_secret)
  if [ -n "$tls" ]; then
    tls_before=$(kn get secret "$tls" -o jsonpath='{.data}' | sha256sum)
  fi
  uid=$(kn get pods -l app.kubernetes.io/component=controller -o jsonpath='{.items[0].metadata.uid}')
  # shellcheck disable=SC2119
  helm_upgrade
  after=$(repository_password_base64)
  token_after=$(api_token_base64)
  if [ -n "$tls" ]; then
    tls_after=$(kn get secret "$tls" -o jsonpath='{.data}' | sha256sum)
  fi
  [ -n "$before" ] && [ "$before" = "$after" ] || fail "helm upgrade changed the bundle repository's password"
  [ -n "$token_before" ] && [ "$token_before" = "$token_after" ] || fail "helm upgrade changed the REST API's token"
  [ "$tls_before" = "$tls_after" ] || fail "helm upgrade changed the TLS certificate"
  [ "$(kn get pods -l app.kubernetes.io/component=controller -o jsonpath='{.items[0].metadata.uid}')" = "$uid" ] \
    || fail "helm upgrade replaced the controller pod"
  echo "password in secret $(repository_secret), token in secret $(api_secret)${tls:+ and certificate in secret $tls} unchanged, controller pod $uid kept"
}

# Whether each job gets a token of its own (the controller's
# STREAMS_API_JOB_TOKENS: true unless "false").
job_tokens_on() {
  [ "$(kn get deployment "$RELEASE" \
    -o jsonpath='{.spec.template.spec.containers[?(@.name=="controller")].env[?(@.name=="STREAMS_API_JOB_TOKENS")].value}')" != false ]
}

# The secret of the token of job $1, as the job's annotation names it, if it
# is a token secret of the job (labels svc=api-token and the job's name).
job_token_secret() {
  local name
  name=$(kn get streamsjob "$1" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/api-token-secret}' 2> /dev/null) || true
  [ -n "$name" ] || return 0
  kn get secrets -l "app=streams,svc=api-token,streams.ibm.com/job=$1" \
    -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' | grep -x -- "$name" || true
}

# Every job's token, base64-encoded as in its secret, one per line.
job_tokens_base64() {
  kn get secrets -l "app=streams,svc=api-token" \
    -o jsonpath='{range .items[*]}{.data.token}{"\n"}{end}'
}

# Each PE pod of PE_SELECTOR gets STREAMS_API_TOKEN from its job's token
# secret (with job tokens; or else the instance's, $1), and never from the
# instance's; a consistent region operator gets its job's in
# STREAMS_JOB_API_TOKEN. Prints what it found.
check_job_token_refs() {
  local instance=$1 pod job ref expected n=0 jobs=""
  while read -r pod job ref; do
    [ -n "$pod" ] || continue
    if job_tokens_on; then
      expected=$(job_token_secret "$job")
      [ -n "$expected" ] || fail "job $job has no token secret (label svc=api-token)"
    else
      expected=$instance
    fi
    [ "$ref" = "$expected" ] || fail "PE pod $pod gets STREAMS_API_TOKEN from secret ${ref:-none}, not $expected"
    n=$((n + 1))
    case " $jobs " in *" $job "*) ;; *) jobs="${jobs:+$jobs }$job" ;; esac
  done < <(kn get pods -l "$PE_SELECTOR" \
    -o go-template='{{range .items}}{{.metadata.name}} {{index .metadata.labels "streams.ibm.com/job"}} {{range (index .spec.containers 0).env}}{{if eq .name "STREAMS_API_TOKEN"}}{{.valueFrom.secretKeyRef.name}}{{end}}{{end}}{{"\n"}}{{end}}')
  [ "$n" -gt 0 ] || fail "no PE pod to check"
  while read -r dep job ref; do
    [ -n "$dep" ] || continue
    if job_tokens_on; then
      [ "$ref" = "$(job_token_secret "$job")" ] \
        || fail "the consistent region operator $dep gets STREAMS_JOB_API_TOKEN from ${ref:-nothing}, not its job's secret"
    else
      [ -z "$ref" ] || fail "the consistent region operator $dep gets a job token without job tokens"
    fi
  done < <(kn get deployments -l svc=consistent-region-operator \
    -o go-template='{{range .items}}{{.metadata.name}} {{index .metadata.labels "streams.ibm.com/job"}} {{range (index .spec.template.spec.containers 0).env}}{{if eq .name "STREAMS_JOB_API_TOKEN"}}{{.valueFrom.secretKeyRef.name}}{{end}}{{end}}{{"\n"}}{{end}}')
  if job_tokens_on; then
    echo "the $n PE pods of $jobs get STREAMS_API_TOKEN from their job's token secret, none the instance's ($instance)"
  else
    echo "job tokens off: the $n PE pods of $jobs get STREAMS_API_TOKEN from the instance's secret $instance"
  fi
}

# The PE pods get the password from the repository's secret and the token
# from their job's (or the API's, without job tokens), and neither the
# password nor any token appears in a resource of the namespace (but its
# secret) or in a log, in clear or in base64.
check_password_hidden() {
  local secret encoded password token_secret token_encoded token refs pod c found
  log "Checking that the bundle repository's password and the REST API's tokens do not leak"
  secret=$(repository_secret)
  encoded=$(repository_password_base64)
  password=$(base64 -d <<< "$encoded")
  [ -n "$password" ] || fail "no password in secret $secret"
  token_secret=$(api_secret)
  token_encoded=$(api_token_base64)
  token=$(base64 -d <<< "$token_encoded")
  [ -n "$token" ] || fail "no token in secret $token_secret"
  refs=$(kn get pods -l "$PE_SELECTOR" \
    -o jsonpath='{range .items[*]}{.spec.containers[0].env[?(@.name=="REDISCLI_AUTH")].valueFrom.secretKeyRef.name}{"\n"}{end}' \
    | sort -u)
  if [ "$PE_BUNDLE_SOURCE" = registry ]; then
    # The init container pulled the bundle: the PE does not use the repository.
    [ -z "$refs" ] || fail "the PE pods of a job whose bundle comes from a registry get REDISCLI_AUTH: $refs"
  else
    [ "$refs" = "$secret" ] || fail "the PE pods do not get REDISCLI_AUTH from secret $secret: $refs"
  fi
  local token_refs
  token_refs=$(check_job_token_refs "$token_secret")
  # Every job's token, in clear and in base64.
  local jobs_tokens=() job_encoded
  while IFS= read -r job_encoded; do
    [ -n "$job_encoded" ] || continue
    jobs_tokens+=(-e "$job_encoded" -e "$(base64 -d <<< "$job_encoded")")
  done < <(job_tokens_base64)
  if job_tokens_on; then
    [ "${#jobs_tokens[@]}" -ge 2 ] || fail "no job token in the namespace"
  fi
  # The TLS keys: lines of their PEM text, and their secrets' base64.
  local keys=() tls key_secret key_encoded line
  tls=$(tls_secret)
  if [ -n "$tls" ]; then
    check_tls_mounts "$tls"
    for key_secret in "$tls" "$(tls_operator_secret)" "$RELEASE-tls-ca"; do
      key_encoded=$(kn get secret "$key_secret" -o jsonpath='{.data.tls\.key}' 2> /dev/null || true)
      [ -n "$key_encoded" ] || continue
      keys+=(-e "${key_encoded:0:200}")
      while IFS= read -r line; do
        keys+=(-e "$line")
      done < <(base64 -d <<< "$key_encoded" | grep -v -- '-----' | sed -n '1,3p')
    done
    [ "${#keys[@]}" -ge 8 ] || fail "no private key in the TLS secrets $tls, $(tls_operator_secret)"
  fi
  # The data plane's keys: the CA's, and each job's.
  local data_keys=0 data_secret data_key
  if data_tls_on; then
    for data_secret in "$RELEASE-data-plane-ca" $(data_tls_secrets); do
      for data_key in ca.key tls.key previous.key; do
        key_encoded=$(kn get secret "$data_secret" -o go-template="{{index .data \"$data_key\"}}" 2> /dev/null || true)
        [ -n "$key_encoded" ] && [ "$key_encoded" != "<no value>" ] || continue
        keys+=(-e "${key_encoded:0:200}")
        while IFS= read -r line; do
          keys+=(-e "$line")
        done < <(base64 -d <<< "$key_encoded" | grep -v -- '-----' | sed -n '1,3p')
        data_keys=$((data_keys + 1))
      done
    done
    [ "$data_keys" -ge 2 ] || fail "no data-plane key (the CA's and the jobs') in the namespace"
  fi
  found=$({
    kn get deployments,replicasets,pods,services,configmaps,events,streamsjobs,streamspes,streamshostpools,streamsprs,streamsimports,streamsexports,streamscrs,streamscros -o yaml
    for pod in $(kn get pods -o name); do
      for c in $(container_names "$pod"); do
        kn logs "$pod" -c "$c" --tail=-1 2>&1 || true
      done
    done
  } | grep -cF -e "$password" -e "$encoded" -e "$token" -e "$token_encoded" -e "PRIVATE KEY-----" "${keys[@]}" "${jobs_tokens[@]}" || true)
  [ "$found" -eq 0 ] || fail "the bundle repository's password, a token of the REST API or a private key appears in $found lines of resources or logs"
  echo "$token_refs"
  if [ "$PE_BUNDLE_SOURCE" = registry ]; then
    echo "PE pods get no REDISCLI_AUTH (their bundle comes from a registry);" \
      "neither the password, the instance's token ($token_secret) nor the $((${#jobs_tokens[@]} / 4)) job token(s) is in a resource or log"
  else
    echo "PE pods get REDISCLI_AUTH from secret $secret;" \
      "neither the password, the instance's token ($token_secret) nor the $((${#jobs_tokens[@]} / 4)) job token(s) is in a resource or log"
  fi
  if [ -n "$tls" ]; then
    echo "no private key (the servers', the CA's) is in a resource but its secret, in an environment, arguments or a log"
  fi
  if [ "$data_keys" -gt 0 ]; then
    echo "no data-plane key ($data_keys: the data-plane CA's, the jobs') is in a resource but its secret, in an environment, arguments or a log"
  fi
}

# "<pod> <secret>" for each secret that a pod of the namespace uses: a volume,
# a projected volume's source, a variable (env or envFrom) of a container or
# an init container.
pod_secrets() {
  # shellcheck disable=SC2016
  kn get pods -o go-template='{{range .items}}{{$p := .metadata.name}}{{range .spec.volumes}}{{if .secret}}{{$p}} {{.secret.secretName}}{{"\n"}}{{end}}{{if .projected}}{{range .projected.sources}}{{if .secret}}{{$p}} {{.secret.name}}{{"\n"}}{{end}}{{end}}{{end}}{{end}}{{range $c := .spec.containers}}{{range .env}}{{if .valueFrom}}{{if .valueFrom.secretKeyRef}}{{$p}} {{.valueFrom.secretKeyRef.name}}{{"\n"}}{{end}}{{end}}{{end}}{{range .envFrom}}{{if .secretRef}}{{$p}} {{.secretRef.name}}{{"\n"}}{{end}}{{end}}{{end}}{{range $c := .spec.initContainers}}{{range .env}}{{if .valueFrom}}{{if .valueFrom.secretKeyRef}}{{$p}} {{.valueFrom.secretKeyRef.name}}{{"\n"}}{{end}}{{end}}{{end}}{{range .envFrom}}{{if .secretRef}}{{$p}} {{.secretRef.name}}{{"\n"}}{{end}}{{end}}{{end}}{{end}}'
}

# Whether the controller runs with data-plane TLS (tls.dataPlane.enabled).
data_tls_on() {
  [ "$(kn get deployment "$RELEASE" \
    -o jsonpath='{.spec.template.spec.containers[?(@.name=="controller")].env[?(@.name=="STREAMS_DATA_TLS")].value}')" = true ]
}

# The data-plane TLS secret of job $1 (default JOB), as its annotation names it.
data_tls_secret() {
  kn get streamsjob "${1:-$JOB}" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/data-tls-secret}' 2> /dev/null
}

# The data-plane TLS secrets of every job.
data_tls_secrets() {
  kn get streamsjobs -o jsonpath='{range .items[*]}{.metadata.annotations.streams\.ibm\.com/data-tls-secret}{"\n"}{end}' \
    | grep -v '^$' || true
}

# A data port of job $1's PEs: "<service> <port>" (an input port's TCP port).
data_port() {
  # shellcheck disable=SC2016
  kn get services -l "streams.ibm.com/job=${1:-$JOB}" \
    -o go-template='{{range .items}}{{$n := .metadata.name}}{{range .spec.ports}}{{if eq .protocol "TCP"}}{{if ne .name "sys-metrics"}}{{$n}} {{.port}}{{"\n"}}{{end}}{{end}}{{end}}{{end}}' \
    | sed -n 1p
}

# The data plane's TLS (tls.dataPlane.enabled), for the job JOB that runs:
# - its secret (its annotation): of the type of the jobs' secrets, owned by
#   the job; its certificate names the job (urn:osstreams:<namespace>:job:
#   <ID>:<name>:<UID>) and chains to the CA of the CA's secret;
# - its PE pods: stamped on:<the secret's name>, the PE container (alone)
#   mounts the secret at /etc/streams/data-tls, TLSv1.3, and the CRLs (the
#   config map <release>-data-plane-crl) at /etc/streams/data-tls-crl; no
#   pod uses the CA's secret, and no other pod the job's (a volume, a
#   projected volume, a variable);
# - the CRLs: the config map has the CA's, signed by it, valid still;
# - a PE's data port: a plain client, a TLS client without a certificate,
#   with TLS 1.2, and with a certificate of another CA that names the job
#   are refused, and what they sent never reaches the sink.
check_data_plane_tls() {
  local secret job_uid job_id pod name stamp vol mounts init env svc port out cert ca next
  log "Checking the data plane's TLS for job $JOB"
  secret=$(data_tls_secret)
  [ -n "$secret" ] || fail "job $JOB has no data-plane TLS secret (annotation streams.ibm.com/data-tls-secret)"
  [ "$(kn get secret "$secret" -o jsonpath='{.type}')" = streams.ibm.com/data-tls ] \
    || fail "the secret $secret of job $JOB is not of type streams.ibm.com/data-tls"
  job_uid=$(kn get streamsjob "$JOB" -o jsonpath='{.metadata.uid}')
  job_id=$(kn get streamsjob "$JOB" -o jsonpath='{.spec.id}')
  [ "$(kn get secret "$secret" -o jsonpath='{.metadata.ownerReferences[0].kind}/{.metadata.ownerReferences[0].uid}')" = "Job/$job_uid" ] \
    || fail "the secret $secret is not owned by job $JOB"
  for pod in $(kn get pods -l "$PE_SELECTOR" -o jsonpath='{.items[*].metadata.name}'); do
    stamp=$(kn get pod "$pod" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/data-tls}')
    [ "$stamp" = "on:$secret" ] || fail "pod $pod has the data-plane TLS stamp '$stamp', not on:$secret"
    vol=$(kn get pod "$pod" -o jsonpath='{.spec.volumes[?(@.name=="data-tls")].secret.secretName}')
    [ "$vol" = "$secret" ] || fail "pod $pod does not mount the secret $secret of its job: '$vol'"
    mounts=$(kn get pod "$pod" -o jsonpath='{.spec.containers[0].volumeMounts[?(@.name=="data-tls")].mountPath}')
    [ "$mounts" = /etc/streams/data-tls ] || fail "the PE container of $pod mounts the data-plane TLS secret at '$mounts'"
    init=$(kn get pod "$pod" -o jsonpath='{.spec.initContainers[*].volumeMounts[?(@.name=="data-tls")].mountPath}')
    [ -z "$init" ] || fail "an init container of $pod mounts the data-plane TLS secret"
    env=$(kn get pod "$pod" -o jsonpath='{.spec.containers[0].env[?(@.name=="STREAMS_TRANSPORT_SECURITY_TYPE")].value}')
    [ "$env" = TLSv1.3 ] || fail "pod $pod has STREAMS_TRANSPORT_SECURITY_TYPE '$env'"
    vol=$(kn get pod "$pod" -o jsonpath='{.spec.volumes[?(@.name=="data-tls-crl")].configMap.name}')
    [ "$vol" = "$RELEASE-data-plane-crl" ] || fail "pod $pod does not mount the CRLs' config map: '$vol'"
    mounts=$(kn get pod "$pod" -o jsonpath='{.spec.containers[0].volumeMounts[?(@.name=="data-tls-crl")].mountPath}')
    [ "$mounts" = /etc/streams/data-tls-crl ] || fail "the PE container of $pod mounts the CRLs at '$mounts'"
    env=$(kn get pod "$pod" -o jsonpath='{.spec.containers[0].env[?(@.name=="STREAMS_DATA_TLS_CRL")].value}')
    [ "$env" = /etc/streams/data-tls-crl/ca.crl ] || fail "pod $pod has STREAMS_DATA_TLS_CRL '$env'"
  done
  # No pod uses the CA's secret, nor a job's secret but its PE pods.
  while read -r pod name; do
    [ -n "$pod" ] || continue
    [ "$name" != "$RELEASE-data-plane-ca" ] || fail "pod $pod uses the data-plane CA's secret"
    if [ "$name" = "$secret" ]; then
      [ "$(kn get pod "$pod" -o jsonpath='{.metadata.labels.streams\.ibm\.com/job}')" = "$JOB" ] \
        || fail "pod $pod, not of job $JOB, uses its data-plane TLS secret"
    fi
  done < <(pod_secrets)
  [ "$(kn get secret "$RELEASE-data-plane-ca" -o jsonpath='{.type}')" = streams.ibm.com/data-tls-ca ] \
    || fail "no data-plane CA secret $RELEASE-data-plane-ca of type streams.ibm.com/data-tls-ca"
  [ -z "$(kn get secret "$RELEASE-data-plane-ca" -o jsonpath='{.data.previous\.key}')" ] \
    || fail "the data-plane CA's secret keeps a previous CA's key"
  # The certificate: the job's name, of the CA.
  mkdir -p "$ARTIFACTS"
  cert=$ARTIFACTS/data-tls-$JOB.crt
  ca=$ARTIFACTS/data-tls-ca.crt
  kn get secret "$secret" -o jsonpath='{.data.tls\.crt}' | base64 -d > "$cert"
  kn get secret "$RELEASE-data-plane-ca" -o jsonpath='{.data.ca\.crt}' | base64 -d > "$ca"
  out=$(openssl x509 -in "$cert" -noout -ext subjectAltName 2>&1)
  grep -qF "URI:urn:osstreams:$NAMESPACE:job:$job_id:$JOB:$job_uid" <<< "$out" \
    || fail "the certificate of job $JOB does not name it: $out"
  openssl verify -CAfile "$ca" "$cert" > /dev/null || fail "the certificate of job $JOB is not of the data-plane CA"
  # The CRLs: the CA's first, signed by it, valid still.
  kn get configmap "$RELEASE-data-plane-crl" -o jsonpath='{.data.ca\.crl}' > "$ARTIFACTS/data-tls.crl"
  out=$(openssl crl -in "$ARTIFACTS/data-tls.crl" -CAfile "$ca" -noout -nextupdate 2>&1) \
    || fail "the CRLs' config map has no CRL of the data-plane CA: $out"
  grep -qi "verify OK" <<< "$out" || fail "the CRL is not signed by the data-plane CA: $out"
  next=$(sed -n 's/^nextUpdate=//p' <<< "$out")
  [ "$(date -d "$next" +%s)" -gt "$(date +%s)" ] || fail "the data-plane CRL expired at $next"
  # A PE's data port refuses whoever has no certificate of the installation.
  read -r svc port <<< "$(data_port)"
  if [ -z "$svc" ] || [ -z "$port" ]; then
    # A job whose PEs have no input port (an exporter of a source alone).
    echo "job $JOB: secret $secret (owned by the job, of type streams.ibm.com/data-tls), its certificate names the job (ID $job_id) and chains to the data-plane CA; its PE containers alone mount it (TLSv1.3, stamp on:$secret) and the CRLs (the CA's valid until $next); no pod uses the CA's secret; its PEs have no data port to probe"
    return 0
  fi
  # shellcheck disable=SC2016
  out=$(client_pod "$JOB-data-probe" '
host=$SVC.$NS
# The name of a headless service resolves once its pods are ready: wait for it,
# then use its address (openssl looks the name up again at each connection, and
# that lookup failed now and then after getent had resolved it).
addr=""
for _ in $(seq 1 60); do
  addr=$(getent hosts "$host" | cut -d " " -f 1 | sed -n 1p)
  [ -n "$addr" ] && break
  sleep 1
done
echo "address: [${addr}]"
case $addr in *:*) target="[$addr]:$PORT" ;; *) target="$addr:$PORT" ;; esac
plain=$({ exec 3<> "/dev/tcp/$addr/$PORT" && printf "\xde\xad\xde\xad\x00\x00\x00\x10INJECTED-TUPLE!!" >&3 && timeout 10 head -c 64 <&3 | od -An -tx1 | tr -d " \n"; } 2>&1)
echo "plain: [${plain}]"
# The alert of the server, else the last error: s_client reports its own chain
# check too. A TLS answer is final; a port not reached is tried again (never a
# refusal into a pass: the checks below want the alert of the server). The
# target is an address: a name lookup (BIO_lookup) is not tried again.
refusal() {
  local out
  for _ in 1 2 3 4 5; do
    out=$(echo INJECTED | timeout 20 openssl s_client -connect "$target" "$@" -quiet 2>&1)
    grep -qi "alert" <<< "$out" && break
    grep -qiE "BIO_connect|connect:errno|Connection refused|No route to host" <<< "$out" || break
    sleep 2
  done
  grep -m 1 -i "alert" <<< "$out" || grep -i "error" <<< "$out" | tail -n 1
}
echo "no certificate: $(refusal -tls1_3)"
echo "TLS 1.2: $(refusal -tls1_2)"
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -keyout /tmp/k.pem -out /tmp/c.pem -subj /CN=intruder -days 1   -addext "subjectAltName=URI:$URI" > /dev/null 2>&1
echo "another CA: $(refusal -tls1_3 -cert /tmp/c.pem -key /tmp/k.pem)"
rm -f /tmp/k.pem /tmp/c.pem
' "SVC=$svc" "PORT=$port" "NS=$NAMESPACE" "URI=urn:osstreams:$NAMESPACE:job:$job_id:$JOB:$job_uid")
  echo "$out"
  grep -qE '^address: \[.+\]$' <<< "$out" || fail "the probe could not resolve $svc.$NAMESPACE"
  local plain_reply
  plain_reply=$(sed -n 's/^plain: \[\(.*\)\]$/\1/p' <<< "$out")
  case $plain_reply in
    "" | 15*) ;;
    *) fail "a plain client got bytes from the data port $svc:$port: $plain_reply" ;;
  esac
  grep -q '^no certificate: .*alert certificate required' <<< "$out" \
    || fail "a TLS client without a certificate was not refused by $svc:$port"
  grep -q '^TLS 1\.2: .*alert protocol version' <<< "$out" || fail "a TLS 1.2 client was not refused by $svc:$port"
  grep -qE '^another CA: .*alert (unknown ca|bad certificate|certificate unknown|decrypt error)' <<< "$out" \
    || fail "a TLS client with a certificate of another CA was not refused by $svc:$port"
  ! grep -q INJECTED <<< "$(kn logs -l "$PE_SELECTOR" -c pe --tail=-1 2> /dev/null)" \
    || fail "what a client without a certificate sent reached a PE"
  echo "job $JOB: secret $secret (owned by the job, of type streams.ibm.com/data-tls), its certificate names the job (ID $job_id) and chains to the data-plane CA; its PE containers alone mount it (TLSv1.3, stamp on:$secret) and the CRLs (the CA's valid until $next); no pod uses the CA's secret; the data port $svc:$port refuses plain clients, TLS clients without a certificate, TLS 1.2 and a certificate of another CA"
}

# The TLS secret of the consistent region operators, as the controller has
# it (the controller's own when they share it).
tls_operator_secret() {
  kn get deployment "$RELEASE" \
    -o jsonpath='{.spec.template.spec.containers[?(@.name=="controller")].env[?(@.name=="STREAMS_TLS_OPERATOR_SECRET")].value}'
}

# Where the TLS secrets go: the controller's ($1) only to the controller pod;
# the operators' only to the operators' pods (and its ca.crt alone to the
# controller); no PE pod mounts a secret of them, nor any pod the CA's (its
# key). The PE pods trust the CA bundle that the controller publishes
# (STREAMS_TLS_CA_FILE in the config map streams-tls-ca-bundle).
check_tls_mounts() {
  local tls=$1 ops pod secret items owner
  ops=$(tls_operator_secret)
  [ -n "$ops" ] || fail "the controller has no STREAMS_TLS_OPERATOR_SECRET"
  # shellcheck disable=SC2016
  while read -r pod secret items; do
    [ -n "$pod" ] || continue
    case $pod in
      "$RELEASE"-*) owner=controller ;;
      *-consistent-region-operator-*) owner=operator ;;
      *) owner=other ;;
    esac
    case $owner:$secret in
      controller:"$tls") ;;
      controller:"$ops") [ "$items" = ca.crt ] || fail "the controller pod mounts $items of $ops, not ca.crt alone" ;;
      operator:"$ops") ;;
      *) fail "pod $pod mounts ${items:-every key} of the TLS secret $secret" ;;
    esac
  done < <(kn get pods -o go-template='{{range .items}}{{$p := .metadata.name}}{{range .spec.volumes}}{{if .secret}}{{if or (eq .secret.secretName "'"$tls"'") (eq .secret.secretName "'"$ops"'")}}{{$p}} {{.secret.secretName}} {{range .secret.items}}{{.key}},{{end}}{{"\n"}}{{end}}{{end}}{{end}}{{end}}' \
    | sed 's/,$//; s/,/ /g')
  grep -qx -- "$RELEASE-tls-ca" <<< "$(pod_secrets | cut -d' ' -f2)" \
    && fail "a pod uses the CA's secret $RELEASE-tls-ca"
  local ca bundle
  ca=$(kn get pods -l "$PE_SELECTOR" \
    -o jsonpath='{range .items[*]}{.spec.containers[0].env[?(@.name=="STREAMS_TLS_CA_FILE")].value}{"\n"}{end}' | sort -u)
  [ "$ca" = /etc/streams/tls-ca/ca.crt ] || fail "the PE pods do not trust the CA bundle: $ca"
  bundle=$(kn get pods -l "$PE_SELECTOR" \
    -o jsonpath='{range .items[*]}{range .spec.volumes[?(@.name=="tls-ca")]}{.configMap.name}{"\n"}{end}{end}' | sort -u)
  [ "$bundle" = streams-tls-ca-bundle ] || fail "the PE pods do not mount the config map streams-tls-ca-bundle: $bundle"
  echo "PE pods mount the CA bundle (config map streams-tls-ca-bundle) and no TLS secret; $tls is the controller's alone, $ops the operators'; no pod mounts the CA's secret"
}

# Every PE of the job reported full connectivity: through the REST API, with
# the token.
pes_fully_connected() {
  local states
  states=$(kn get streamspes -l "streams.ibm.com/job=$JOB" \
    -o jsonpath='{range .items[*]}{.spec.connectivity}{"\n"}{end}')
  [ -n "$states" ] && ! grep -qvx Full <<< "$states"
}

# The controller refused no request of a PE: their paths have /pe/<id> (each
# refusal, 401 or 403, is logged at debug level, the level of the tests).
# check_api_auth's own, for the job e2e-intruder, do not count, nor those
# that match REFUSALS_EXPECTED (an extended regular expression: the requests
# that a test makes to be refused).
check_no_pe_refused() {
  local logs refused
  logs=$(kn logs "deployment/$RELEASE" -c controller --tail=-1 2>&1) || fail "cannot read the controller log"
  refused=$(grep -E "Refused [A-Z]+ /api/[^ ]*/pe/[0-9]+" <<< "$logs" | grep -v "/job/e2e-intruder/" \
    | { if [ -n "${REFUSALS_EXPECTED:-}" ]; then grep -vE "$REFUSALS_EXPECTED"; else cat; fi; } || true)
  [ -z "$refused" ] || fail "the REST API refused requests of the PEs:
$(head -n 5 <<< "$refused")"
}

# The controller waited for the bundle repository when it started instead of
# failing to connect to it, and refused no request of a PE.
check_controller_log() {
  check_no_pe_refused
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

# The records that the sink printed (SINK_RECORD), over the PE pods; the
# arguments go to kubectl logs.
# shellcheck disable=SC2120
pe_sink_records() {
  { kn logs -l "$PE_SELECTOR" -c pe --tail=-1 "$@" 2> /dev/null || true; } \
    | { sink_records "$SINK_RECORD" || true; }
}

tuples_printed() {
  [ "$(pe_sink_records | wc -l)" -ge "$MIN_TUPLES" ]
}

# Every PE pod runs on the heap allocator PE_ALLOCATOR: its bootstrap (set -x)
# shows the library it preloads (streams-allocator).
check_pe_allocator() {
  local pod out n=0
  for pod in $(kn get pods -l "$PE_SELECTOR" -o name); do
    # The whole log first: grep -q would stop reading it, and pipefail fail.
    out=$(kn logs "$pod" -c pe --tail=-1 2> /dev/null) || fail "cannot read the log of $pod"
    if grep -qE '^\+ export LD_PRELOAD=[^ ]*libmimalloc\.so\.2' <<< "$out"; then
      [ "$PE_ALLOCATOR" = mimalloc ] || fail "$pod preloads mimalloc, expected $PE_ALLOCATOR"
    else
      [ "$PE_ALLOCATOR" = glibc ] || fail "$pod does not preload mimalloc"
    fi
    n=$((n + 1))
  done
  echo "PE heap allocator: $PE_ALLOCATOR in $n pods"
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
  pe_sink_records | tail -n 5
  check_pe_allocator

  # The PEs refresh their metrics every 5 seconds (K8SMetricsThread), and
  # the sink can print its tuples sooner: wait for the counter.
  local submitted processed
  wait_for "the PE metrics to count a tuple that crossed from one PE to the other" \
    "$TIMEOUT" tuples_crossed
  submitted=$(pe_metric_sum pe_output_n_tuples_submitted)
  processed=$(pe_metric_sum pe_input_n_tuples_processed)
  echo "PE metrics: pe_output_n_tuples_submitted=$submitted pe_input_n_tuples_processed=$processed"
  [ "$processed" -gt 0 ] || fail "no tuple crossed from one PE to the other (pe_input_n_tuples_processed=0)"
  wait_for "every PE to report full connectivity through the REST API" "$TIMEOUT" pes_fully_connected
  kn get streamspes -l "streams.ibm.com/job=$JOB" \
    -o custom-columns=NAME:.metadata.name,CONNECTIVITY:.spec.connectivity
  check_no_pe_refused
  if data_tls_on; then
    check_data_plane_tls
  else
    echo "data-plane TLS is off (tls.dataPlane.enabled=false): the PEs connect in clear"
  fi
  check_password_hidden
  # What the script that sourced this one checks of the running job.
  if declare -F check_running_job > /dev/null; then
    check_running_job
  fi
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
  check_api_auth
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
