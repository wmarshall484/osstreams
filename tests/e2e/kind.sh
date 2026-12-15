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
# and appear in no resource or log.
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
#   PE_ALLOCATOR   heap allocator every PE must preload: mimalloc (default,
#                  the runtime image's) or glibc (with
#                  CHART_SET=processingElements.allocator=glibc)
#
# Another application (tests/e2e/python.sh) sets, with SAB:
#   JOB            job name, as in the manifest (default e2e)
#   JOB_MANIFEST   the Job resource (default tests/e2e/manifests/job.yaml)
#   SAB_NAME       bundle name in the repository, as in the manifest
#                  (default e2e.Main.sab)
#   SINK_PATTERN   extended regular expression of a line the sink prints
#                  per tuple (default ^E2E received tuple)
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
NAMESPACE=${NAMESPACE:-streams}
POD_SECURITY=${POD_SECURITY-restricted}
ARTIFACTS=$(realpath -m "${ARTIFACTS:-$ROOT/build/e2e}")
KEEP=${KEEP:-0}
TIMEOUT=${TIMEOUT:-300}
MIN_TUPLES=${MIN_TUPLES:-20}
PE_ALLOCATOR=${PE_ALLOCATOR:-mimalloc}
CHART_SET=${CHART_SET:-}
PE_BUNDLE_SOURCE=${PE_BUNDLE_SOURCE:-repository}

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
# kubectl port-forward to the service streams-api, with curl. Prints the HTTP
# status, and the body to $API_BODY if set.
#   api_request AUTH METHOD PATH [JSON BODY]   (AUTH: token, wrong or none)
api_request() {
  local auth=$1 method=$2 path=$3 body=${4:-} out pid port status _
  out=$(mktemp)
  k -n "$NAMESPACE" port-forward service/streams-api :10000 > "$out" 2>&1 &
  pid=$!
  for _ in $(seq 1 100); do
    port=$(sed -n 's/^Forwarding from 127\.0\.0\.1:\([0-9]*\) .*/\1/p' "$out" | head -n 1)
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
  status=$(api_authorization "$auth" | curl "${args[@]}" "http://127.0.0.1:$port$path") || true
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

# A pod of the namespace, without the token or with a wrong one, must get 401
# and a Bearer challenge from the REST API, whatever the path; with the token
# (from the secret, as the PEs get it), 200. Plain bash: the runtime image has
# no HTTP client.
check_api_auth() {
  local pod=e2e-api-auth host=streams-api.$NAMESPACE out script line
  log "Checking that the REST API refuses a client without the token"
  # shellcheck disable=SC2016
  script='
req() {
  local label=$1 method=$2 path=$3 auth=$4 body=4 status="" challenge="" line
  if ! exec 3<> "/dev/tcp/$HOST/10000"; then
    echo "$label: unreachable"
    return
  fi
  {
    printf "%s %s HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n" "$method" "$path" "$HOST"
    if [ -n "$auth" ]; then printf "Authorization: %s\r\n" "$auth"; fi
    printf "Content-Type: application/json\r\nContent-Length: %s\r\n\r\n%s" "${#body}" "$body"
  } >&3
  IFS=" " read -r -t 30 _ status _ <&3
  while IFS= read -r -t 30 line <&3; do
    line=${line%$'"'"'\r'"'"'}
    [ -z "$line" ] && break
    case ${line,,} in
      www-authenticate:*) challenge=${line#*: } ;;
    esac
  done
  exec 3<&-
  echo "$label: $status $challenge"
}
req none GET /api/state ""
req unknown-path GET /api/no/such/path ""
req width PUT /api/state/job/e2e/pr/none/width ""
req pe GET /api/subscriptions/job/e2e-intruder/pe/0 ""
req wrong GET /api/state "Bearer wrong-token"
req basic GET /api/state "Basic dXNlcjpwYXNzd29yZA=="
req token GET /api/state "Bearer $TOKEN"
'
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
    - name: client
      image: $RUNTIME_IMAGE
      imagePullPolicy: IfNotPresent
      command:
        - bash
        - -c
        - |
$(sed 's/^/          /' <<< "$script")
      env:
        - name: HOST
          value: $host
        - name: TOKEN
          valueFrom:
            secretKeyRef:
              name: $(api_secret)
              key: token
      securityContext:
        allowPrivilegeEscalation: false
        capabilities:
          drop: ["ALL"]
YAML
  wait_for "pod $pod to complete" "$TIMEOUT" pod_completed "$pod"
  out=$(kn logs "$pod")
  echo "$out"
  kn delete pod "$pod" --wait=false > /dev/null
  for line in none unknown-path width pe basic; do
    grep -qE "^$line: 401 Bearer realm=\"streams\"\$" <<< "$out" \
      || fail "the REST API did not refuse a request without the token ($line)"
  done
  grep -qE '^wrong: 401 Bearer realm="streams", error="invalid_token"$' <<< "$out" \
    || fail "the REST API did not refuse a wrong token"
  grep -qE '^token: 200 *$' <<< "$out" || fail "the REST API refused its token"
}

# An upgrade of the release keeps the password and the token, and so the
# controller pod.
check_upgrade_keeps_password() {
  local before after token_before token_after uid
  log "Upgrading the release: the bundle repository's password and the REST API's token must stay"
  before=$(repository_password_base64)
  token_before=$(api_token_base64)
  uid=$(kn get pods -l app.kubernetes.io/component=controller -o jsonpath='{.items[0].metadata.uid}')
  helm_upgrade
  after=$(repository_password_base64)
  token_after=$(api_token_base64)
  [ -n "$before" ] && [ "$before" = "$after" ] || fail "helm upgrade changed the bundle repository's password"
  [ -n "$token_before" ] && [ "$token_before" = "$token_after" ] || fail "helm upgrade changed the REST API's token"
  [ "$(kn get pods -l app.kubernetes.io/component=controller -o jsonpath='{.items[0].metadata.uid}')" = "$uid" ] \
    || fail "helm upgrade replaced the controller pod"
  echo "password in secret $(repository_secret) and token in secret $(api_secret) unchanged, controller pod $uid kept"
}

# The PE pods get the password from the repository's secret and the token
# from the API's, and neither appears in a resource of the namespace (but its
# secret) or in a log, in clear or in base64.
check_password_hidden() {
  local secret encoded password token_secret token_encoded token refs pod c found
  log "Checking that the bundle repository's password and the REST API's token do not leak"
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
  refs=$(kn get pods -l "$PE_SELECTOR" \
    -o jsonpath='{range .items[*]}{.spec.containers[0].env[?(@.name=="STREAMS_API_TOKEN")].valueFrom.secretKeyRef.name}{"\n"}{end}' \
    | sort -u)
  [ "$refs" = "$token_secret" ] || fail "the PE pods do not get STREAMS_API_TOKEN from secret $token_secret: $refs"
  found=$({
    kn get deployments,replicasets,pods,services,configmaps,events,streamsjobs,streamspes,streamshostpools,streamsprs,streamsimports,streamsexports,streamscrs,streamscros -o yaml
    for pod in $(kn get pods -o name); do
      for c in $(container_names "$pod"); do
        kn logs "$pod" -c "$c" --tail=-1 2>&1 || true
      done
    done
  } | grep -cF -e "$password" -e "$encoded" -e "$token" -e "$token_encoded" || true)
  [ "$found" -eq 0 ] || fail "the bundle repository's password or the REST API's token appears in $found lines of resources or logs"
  if [ "$PE_BUNDLE_SOURCE" = registry ]; then
    echo "PE pods get no REDISCLI_AUTH (their bundle comes from a registry) and STREAMS_API_TOKEN" \
      "from secret $token_secret; neither the password nor the token is in a resource or log"
  else
    echo "PE pods get REDISCLI_AUTH from secret $secret and STREAMS_API_TOKEN from secret $token_secret;" \
      "neither the password nor the token is in a resource or log"
  fi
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
# refusal is logged at debug level, the level of the tests). check_api_auth's
# own, for the job e2e-intruder, do not count.
check_no_pe_refused() {
  local logs refused
  logs=$(kn logs "deployment/$RELEASE" -c controller --tail=-1 2>&1) || fail "cannot read the controller log"
  refused=$(grep -E "Refused [A-Z]+ /api/[^ ]*/pe/[0-9]+" <<< "$logs" | grep -v "/job/e2e-intruder/" || true)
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

tuples_printed() {
  [ "$(kn logs -l "$PE_SELECTOR" -c pe --tail=-1 2> /dev/null | grep -cE "$SINK_PATTERN")" -ge "$MIN_TUPLES" ]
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
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 | grep -E "$SINK_PATTERN" | tail -n 5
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
