#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of bundles in OCI registries. The SPL application of
# kind.sh is pushed with oras to two local registries on the kind network
# (kind's local registry setup): one anonymous, one that wants a user name
# and password. Two jobs name their bundle by an oci:// URL; the controller
# pulls it into the bundle repository and their processing elements must run
# and pass tuples to each other:
#
#  1. oci://kind-registry:5000/e2e/app:1.0 (tests/e2e/manifests/oci-job.yaml):
#     a tag, anonymous, no bundle name (the controller derives one);
#  2. oci://kind-registry-auth:5000/e2e/app@sha256:<digest>: a digest, the
#     credentials in a kubernetes.io/dockerconfigjson secret, pull policy
#     Always, a bundle name.
#
# Both registries speak plain HTTP, which the chart's
# controller.insecureRegistries allows.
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

export JOB=oci
export JOB_MANIFEST=$ROOT/tests/e2e/manifests/oci-job.yaml
export CLUSTER=${CLUSTER:-osstreams-e2e-oci}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/oci}
export CHART_SET="controller.insecureRegistries[0]=$REGISTRY:5000 controller.insecureRegistries[1]=$AUTH_REGISTRY:5000"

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

main_oci "$@"
