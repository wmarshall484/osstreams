#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of bundles in OCI registries. The SPL application of
# kind.sh is pushed with oras to two local registries on the kind network
# (kind's local registry setup): one anonymous, one that wants a user name
# and password. Two jobs name their bundle by an oci:// URL; the controller
# pulls it into the bundle repository and pins the job to it (the job's
# annotation streams.ibm.com/bundle: the manifest's and the bundle's
# digests), the init container of every PE pod pulls the bundle by that
# digest (its log says so), and the processing elements must run and pass
# tuples to each other:
#
#  1. oci://kind-registry:5000/e2e/app:1.0 (tests/e2e/manifests/oci-job.yaml):
#     a tag, anonymous, no bundle name (the controller derives one);
#  2. oci://kind-registry-auth:5000/e2e/app@sha256:<digest>: a digest, the
#     credentials in a kubernetes.io/dockerconfigjson secret, pull policy
#     Always, a bundle name.
#
# Both registries speak plain HTTP, which the chart's
# controller.insecureRegistries allows. The PE containers of these jobs have
# neither the bundle repository's password nor the registry's credentials:
# the secret is mounted into the init container only, and the password is in
# no resource of the namespace but the secret, in no log, and not in the PE
# container's environment.
#
# Sourced (tests/e2e/oci-pin.sh), it only defines its functions and settings.
#
# Usage: tests/e2e/oci.sh
#
# Needs what kind.sh needs, and oras (ORAS).
#
# Environment: as kind.sh (RUNTIME_IMAGE, SAB, CLUSTER (default
# osstreams-e2e-oci), KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY, ARTIFACTS
# (default build/e2e/oci), KEEP, TIMEOUT, MIN_TUPLES), and
#   ORAS            oras binary (default oras)
#   REGISTRY_IMAGE  the registry image (distribution), pinned by digest
#   REGISTRY_PORT   host port of the anonymous registry (default 5001); the
#                   other one listens on the next port
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
ORAS=${ORAS:-oras}
REGISTRY_IMAGE=${REGISTRY_IMAGE:-registry:3.1.4@sha256:478f5cb50b0be69cec368703677c25cfc92f69b47dc35ad0d79f797f461f00d2}
REGISTRY_PORT=${REGISTRY_PORT:-5001}
AUTH_REGISTRY_PORT=$((REGISTRY_PORT + 1))
# Names on the kind network, as in the URLs of the jobs.
REGISTRY=kind-registry
AUTH_REGISTRY=kind-registry-auth
REGISTRY_USER=e2e
REGISTRY_PASSWORD=e2e-password
MEDIA_TYPE=application/vnd.osstreams.sab.v1+zip
REGISTRY_LABEL=osstreams-e2e=oci

export JOB=${JOB:-oci}
export JOB_MANIFEST=${JOB_MANIFEST:-$ROOT/tests/e2e/manifests/oci-job.yaml}
export CLUSTER=${CLUSTER:-osstreams-e2e-oci}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/oci}
export CHART_SET="${CHART_SET:+$CHART_SET }controller.insecureRegistries[0]=$REGISTRY:5000 controller.insecureRegistries[1]=$AUTH_REGISTRY:5000"
# The PEs get the bundle from the registry, in the init container of their pod.
export PE_BUNDLE_SOURCE=registry

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

oci_cleanup() {
  local rc=$?
  set +e
  local name
  for name in "$REGISTRY" "$AUTH_REGISTRY"; do
    if [ "$rc" -ne 0 ]; then
      mkdir -p "$ARTIFACTS/diagnostics"
      docker logs "$name" > "$ARTIFACTS/diagnostics/logs-$name.txt" 2>&1
    fi
    if [ "$KEEP" != 1 ]; then
      docker rm -f "$name" > /dev/null 2>&1
    fi
  done
  (exit "$rc")
  cleanup
}

# start_registry NAME PORT [docker run arguments...]
start_registry() {
  local name=$1 port=$2
  shift 2
  if docker container inspect "$name" > /dev/null 2>&1; then
    [ -n "$(docker ps -aq --filter "name=^$name\$" --filter "label=$REGISTRY_LABEL")" ] \
      || fail "a container $name exists that this test did not create"
    docker rm -f "$name" > /dev/null
  fi
  log "Starting registry $name on 127.0.0.1:$port"
  docker run -d --name "$name" --label "$REGISTRY_LABEL" -p "127.0.0.1:$port:5000" "$@" \
    "$REGISTRY_IMAGE" > /dev/null
}

registry_up() {
  curl -fs -o /dev/null --noproxy '*' "http://127.0.0.1:$1/v2/" \
    || [ "$(curl -s -o /dev/null -w '%{http_code}' --noproxy '*' "http://127.0.0.1:$1/v2/")" = 401 ]
}

start_registries() {
  docker pull -q "$REGISTRY_IMAGE" > /dev/null
  start_registry "$REGISTRY" "$REGISTRY_PORT"
  start_registry "$AUTH_REGISTRY" "$AUTH_REGISTRY_PORT" \
    -v "$ROOT/tests/e2e/registry/htpasswd:/auth/htpasswd:ro" \
    -e REGISTRY_AUTH=htpasswd \
    -e REGISTRY_AUTH_HTPASSWD_REALM=osstreams-e2e \
    -e REGISTRY_AUTH_HTPASSWD_PATH=/auth/htpasswd
  wait_for "registry $REGISTRY" 60 registry_up "$REGISTRY_PORT"
  wait_for "registry $AUTH_REGISTRY" 60 registry_up "$AUTH_REGISTRY_PORT"
}

# The cluster reaches the registries by name on the kind network.
connect_registries() {
  local name
  for name in "$REGISTRY" "$AUTH_REGISTRY"; do
    if [ "$(docker inspect -f '{{json .NetworkSettings.Networks.kind}}' "$name")" = null ]; then
      docker network connect kind "$name"
    fi
  done
}

# oras ARGS...: in the bundle's directory (oras takes relative file names).
oras_in_sab_dir() {
  (cd "$(dirname "$SAB")" && "$ORAS" "$@")
}

push_bundles() {
  local file
  file="$(basename "$SAB"):$MEDIA_TYPE"
  log "Pushing $(basename "$SAB") to $REGISTRY and $AUTH_REGISTRY"
  oras_in_sab_dir push --plain-http "localhost:$REGISTRY_PORT/e2e/app:1.0" "$file"
  oras_in_sab_dir push --plain-http --username "$REGISTRY_USER" --password-stdin \
    "localhost:$AUTH_REGISTRY_PORT/e2e/app:1.0" "$file" <<< "$REGISTRY_PASSWORD"
  # Pulling from the registry with credentials needs them.
  if curl -fs -o /dev/null --noproxy '*' \
      "http://127.0.0.1:$AUTH_REGISTRY_PORT/v2/e2e/app/manifests/1.0"; then
    fail "$AUTH_REGISTRY serves the bundle without credentials"
  fi
  AUTH_DIGEST=$("$ORAS" resolve --plain-http --username "$REGISTRY_USER" --password-stdin \
    "localhost:$AUTH_REGISTRY_PORT/e2e/app:1.0" <<< "$REGISTRY_PASSWORD")
  [[ "$AUTH_DIGEST" =~ ^sha256:[0-9a-f]{64}$ ]] || fail "oras resolve gave '$AUTH_DIGEST'"
  echo "Manifest in $AUTH_REGISTRY: $AUTH_DIGEST"
}

# True once the job has a SubmissionFailed event whose message matches $2.
submission_failed() {
  grep -qE "$2" <<< "$(kn get events -o jsonpath='{.items[*].message}' \
    --field-selector "involvedObject.name=$1,reason=SubmissionFailed")"
}

# redis-cli in the repository container, which has its password.
repository() {
  kn exec "deployment/$RELEASE" -c repository -- redis-cli "$@"
}

# check_repository NAME MANIFEST_DIGEST: the controller stored the bundle
# under NAME (the name the PEs fetched it by), pulled from that manifest.
check_repository() {
  local name=$1 digest=$2 source
  [ "$(repository HSTRLEN apps "$name")" = "$(stat -c %s "$SAB")" ] \
    || fail "the repository does not hold the $(stat -c %s "$SAB") bytes of $name"
  source=$(repository HGET apps:sources "$name")
  echo "Repository: $name from $source"
  [[ "$source" == *"\"manifest\":\"$digest\""* ]] \
    || fail "the repository's record of $name is not from manifest $digest"
}

# The bundle pin of a job: the JSON of its annotation streams.ibm.com/bundle.
pin_of() {
  kn get streamsjob "$1" -o jsonpath='{.metadata.annotations.streams\.ibm\.com/bundle}'
}

# The digest of a bundle file, as the pin writes it.
sha256_of() {
  echo "sha256:$(sha256sum "$1" | cut -d' ' -f1)"
}

# The PE pods of job $1.
pe_pods_of() {
  kn get pods -l "app=streams,svc=pe,streams.ibm.com/job=$1" -o name
}

# check_pinned JOB MANIFEST_DIGEST FILE: the job is pinned to the bundle FILE
# (its digest and size) of that manifest, and every PE pod of the job pulls
# it in its init container and reads it from there.
check_pinned() {
  local job=$1 manifest=$2 file=$3 blob size pin pod args env
  blob=$(sha256_of "$file")
  size=$(stat -c %s "$file")
  pin=$(pin_of "$job")
  echo "Job $job: streams.ibm.com/bundle: $pin"
  [[ $pin == *"\"manifest\":\"$manifest\""* ]] || fail "job $job is not pinned to manifest $manifest"
  [[ $pin == *"\"blob\":\"$blob\",\"size\":$size}" ]] || fail "job $job is not pinned to $blob ($size bytes)"
  for pod in $(pe_pods_of "$job"); do
    args=$(kn get "$pod" -o jsonpath='{.spec.initContainers[?(@.name=="bundle")].args}')
    [[ $args == *'"--blob","'"$blob"'"'* ]] || fail "$pod does not pull $blob: $args"
    env=$(kn get "$pod" -o jsonpath='{range .spec.containers[?(@.name=="pe")].env[*]}{.name}={.value}{"\n"}{end}')
    grep -qx 'STREAMS_SAB_FILE=/bundle/bundle.sab' <<< "$env" \
      || fail "the PE container of $pod does not read the bundle the init container pulled"
  done
}

# check_pulled POD FILE: the init container of the pod pulled the bundle FILE
# by its digest, and checked it.
check_pulled() {
  local pod=${1#pod/} blob log
  blob=$(sha256_of "$2")
  log=$(kn logs "$pod" -c bundle)
  echo "$pod: $(grep ': pulled ' <<< "$log")"
  grep -qE ": pulled [^ ]*@$blob: $(stat -c %s "$2") bytes in [0-9]+ ms \(.*\), digest verified" <<< "$log" \
    || fail "the init container of $pod did not pull $blob: $log"
}

# check_registry_credentials_hidden SECRET JOB: the PE pods of the job mount
# the registry secret into their init container only; their PE containers
# neither mount it nor refer to it, and their environment (the container's
# and the PE process's) has none of the credentials; the password, the auth
# string and the secret's data are in no resource of the namespace but the
# secret, and in no log.
check_registry_credentials_hidden() {
  local secret=$1 job=$2 auth config password64 volume pod mounts refs found
  log "Checking that the registry credentials of secret $secret do not leak"
  auth=$(printf '%s:%s' "$REGISTRY_USER" "$REGISTRY_PASSWORD" | base64 -w0)
  password64=$(printf '%s' "$REGISTRY_PASSWORD" | base64 -w0)
  config=$(kn get secret "$secret" -o jsonpath='{.data.\.dockerconfigjson}')
  [ -n "$config" ] || fail "secret $secret has no .dockerconfigjson"
  for pod in $(pe_pods_of "$job"); do
    volume=$(kn get "$pod" -o jsonpath="{.spec.volumes[?(@.secret.secretName==\"$secret\")].name}")
    [ -n "$volume" ] || fail "$pod has no volume of secret $secret"
    mounts=$(kn get "$pod" -o jsonpath='{.spec.initContainers[?(@.name=="bundle")].volumeMounts[*].name}')
    grep -qw "$volume" <<< "$mounts" || fail "the init container of $pod does not mount $volume"
    mounts=$(kn get "$pod" -o jsonpath='{.spec.containers[*].volumeMounts[*].name}')
    ! grep -qw "$volume" <<< "$mounts" || fail "a container of $pod mounts the registry credentials"
    refs=$(kn get "$pod" -o jsonpath='{.spec.containers[*].env[*].valueFrom.secretKeyRef.name} {.spec.containers[*].envFrom[*].secretRef.name}')
    ! grep -qw "$secret" <<< "$refs" || fail "a container of $pod refers to secret $secret"
    found=$({
      kn exec "${pod#pod/}" -c pe -- env
      kn exec "${pod#pod/}" -c pe -- sh -c 'tr "\0" "\n" < /proc/1/environ'
      kn exec "${pod#pod/}" -c pe -- sh -c 'ls -A /etc/streams/registry 2>&1 || true'
    } | grep -cF -e "$REGISTRY_PASSWORD" -e "$auth" -e "$password64" -e config.json || true)
    [ "$found" -eq 0 ] || fail "the PE container of $pod sees the registry credentials ($found lines)"
  done
  found=$({
    kn get deployments,replicasets,pods,services,configmaps,events,streamsjobs,streamspes,streamshostpools,streamsprs,streamsimports,streamsexports -o yaml
    for pod in $(kn get pods -o name); do
      for c in $(container_names "$pod"); do
        kn logs "$pod" -c "$c" --tail=-1 2>&1 || true
      done
    done
    kn logs "deployment/$RELEASE" -c controller --tail=-1 2>&1 || true
  } | grep -cF -e "$REGISTRY_PASSWORD" -e "$auth" -e "$password64" -e "$config" || true)
  [ "$found" -eq 0 ] || fail "the registry credentials appear in $found lines of resources or logs"
  echo "Secret $secret: mounted into the init containers only; the PE containers, the resources and the logs have none of its credentials"
}

# What run_job checks of each job while it runs (kind.sh): the pin, the
# init containers' pulls, and for the job with a secret its credentials.
check_running_job() {
  local pod
  check_pinned "$JOB" "$EXPECTED_MANIFEST" "$SAB"
  for pod in $(pe_pods_of "$JOB"); do
    check_pulled "$pod" "$SAB"
  done
  if [ -n "${EXPECTED_SECRET:-}" ]; then
    check_registry_credentials_hidden "$EXPECTED_SECRET" "$JOB"
  fi
}

main_oci() {
  mkdir -p "$ARTIFACTS"
  trap oci_cleanup EXIT
  for tool in docker curl "$KIND" "$KUBECTL" "$HELM" "$ORAS"; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  "$ORAS" version
  build_sab
  start_registries
  push_bundles
  create_cluster
  connect_registries
  install_chart
  [ -z "$(repository HKEYS apps)" ] || fail "the bundle repository is not empty"

  # 1. Tag, anonymous, the bundle name derived from the reference:
  #    <last component>-<tag>-<8 hex digits of sha256(registry/repository)>.sab
  local name digest
  name="app-1.0-$(printf %s "$REGISTRY:5000/e2e/app" | sha256sum | cut -c1-8).sab"
  digest=$("$ORAS" resolve --plain-http "localhost:$REGISTRY_PORT/e2e/app:1.0")
  EXPECTED_MANIFEST=$digest
  run_job
  check_repository "$name" "$digest"

  # A tag that does not exist: the submission fails, and says why.
  log "Submitting a job whose bundle does not exist"
  sed -e "s#name: $JOB\$#name: $JOB-missing#" -e "s#e2e/app:1.0#e2e/app:missing#" \
    "$ROOT/tests/e2e/manifests/oci-job.yaml" > "$ARTIFACTS/oci-job-missing.yaml"
  kn apply -f "$ARTIFACTS/oci-job-missing.yaml"
  wait_for "a SubmissionFailed event of job $JOB-missing" "$TIMEOUT" \
    submission_failed "$JOB-missing" "e2e/app:missing.*not found"
  kn get events --field-selector "involvedObject.name=$JOB-missing,reason=SubmissionFailed" \
    -o jsonpath='{.items[0].message}'
  echo
  kn delete streamsjob "$JOB-missing" --wait=true --timeout "${TIMEOUT}s"

  # 2. Digest, credentials from a secret, pull policy Always.
  log "Creating the registry secret"
  kn create secret docker-registry e2e-registry \
    --docker-server="$AUTH_REGISTRY:5000" \
    --docker-username="$REGISTRY_USER" --docker-password="$REGISTRY_PASSWORD" \
    --dry-run=client -o yaml | kn apply -f -
  JOB_MANIFEST=$ARTIFACTS/oci-job-digest.yaml
  cat > "$JOB_MANIFEST" << EOF
apiVersion: streams.ibm.com/v1
kind: Job
metadata:
  name: $JOB
spec:
  bundle:
    name: e2e.Main.sab
    url: oci://$AUTH_REGISTRY:5000/e2e/app@$AUTH_DIGEST
    secret: e2e-registry
    pullPolicy: Always
  fusion:
    manual: 2
EOF
  cat "$JOB_MANIFEST"
  EXPECTED_MANIFEST=$AUTH_DIGEST
  EXPECTED_SECRET=e2e-registry
  run_job
  check_repository e2e.Main.sab "$AUTH_DIGEST"

  log "Controller log of the pulls"
  kn logs "deployment/$RELEASE" -c controller --tail=-1 \
    | grep -E "Bundle .*(pulled from|, manifest sha256|already)" || true
  check_controller_log

  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main_oci "$@"
fi
