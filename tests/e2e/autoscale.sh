#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of autoscaling: KEDA changes the width of a parallel region
# on the PEs' metrics in Prometheus, as docs/modernization/KUBERNETES.md
# (Autoscaling) describes it.
#
# The cluster runs the Prometheus Operator, a Prometheus that selects the
# chart's ServiceMonitor (metrics.serviceMonitor.enabled, its label
# release=e2e, a scrape every 5 seconds), and KEDA. The application
# tests/e2e/autoscale has a source, Load, whose rate the test sets (the file
# /data/rate, on a persistent volume claim that every PE mounts), a parallel
# region of width 1, Work, whose channels handle up to 100 tuples per second
# each, and a sink that prints every tuple; legacy fusion: width + 2 PE pods.
# The ScaledObject tests/e2e/manifests/autoscale-scaledobject.yaml scales
# the ParallelRegion autoscale-0 through its scale subresource: one channel
# per 60 tuples per second into the region (the rate of
# op_output_n_tuples_submitted of Load), from 1 to 4, a scale-down
# stabilization window of 120 seconds, and ignoreNullValues "false": an
# empty query is an error, which keeps the width, not 0, which would narrow
# the region.
#
#  1. Low load (40 tuples per second): the width stays 1 while the
#     autoscaler has no metric yet (until Prometheus has two scrapes of the
#     source) and once it reads 30 to 60 (Prometheus has a minute of it) and
#     wants 1.
#  2. High load (160): the width must reach 3 (160 / 60, rounded
#     up), and no more, within SCALE_UP_WITHIN seconds, and stay 3 for
#     HOLD_HIGH seconds, through the dip of the rate that the restart of the
#     PEs causes; the query must then read more than 120.
#  3. Low load again: the width must come back to 1 within SCALE_DOWN_WITHIN
#     seconds, the query below 60 when it does and then 30 to 60: the load
#     narrowed the region, not a missing metric.
#
# After each phase the job must run the width as parallel.sh checks it (the
# job resubmitted, status.width and the scale subresource, the selector of
# the channels' pods, width + 2 PE pods, every channel delivering tuples
# tagged with the width), and the sink must have printed every tuple of the
# source's current run once: none twice, none missing but the last SLACK
# (still in flight), none tagged with another width. In the timeline (at
# least 6 samples a phase) the width stays 1 in phase 1, goes from 1 to 3 and
# only up in phase 2, from 3 to 1 and only down in phase 3, never above 3.
# Every container of the monitoring stack and KEDA must run an image pinned
# by digest, and every pinned image must run. Width changes lose the
# tuples in flight in the PEs that restart (the region has no consistent
# region); the source starts a new run.
#
# $ARTIFACTS/autoscale-summary.txt has a line per phase,
# autoscale-timeline.txt the load, the query's value, the autoscaler's
# metric and desired width, the region's width and the job every 5 seconds,
# autoscale-metrics.txt the PEs' metrics at each width.
#
# Usage: tests/e2e/autoscale.sh
#
# Needs what kind.sh needs, and curl, sha256sum and python3. The manifests of
# the Prometheus Operator and KEDA are downloaded from their GitHub releases
# and checked against their sha256; every image is pinned by digest. The kind
# node pulls the images of the Prometheus Operator, Prometheus and KEDA, or,
# with PRELOAD_IMAGES=1, this host pulls them and loads them into the node
# (for hosts whose kind nodes cannot reach ghcr.io and quay.io).
#
# Environment: as parallel.sh (RUNTIME_IMAGE, SAB, CLUSTER (default
# osstreams-e2e-autoscale), KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY,
# ARTIFACTS (default build/e2e/autoscale), KEEP, TIMEOUT, MIN_PER_CHANNEL),
# and
#   DOWNLOADS          where the manifests are downloaded (default
#                      build/e2e-downloads)
#   SCALE_UP_WITHIN    seconds the width may take to reach 3, and
#   SCALE_DOWN_WITHIN  to come back to 1 (default from the ScaledObject: the
#                      query's range, and down the scale-down window, plus 90
#                      seconds a step: 240 and 360)
#   HOLD_HIGH          seconds it must then stay 3 (default 90)
#   SLACK              tuples at the end of a run that may still be in
#                      flight (default 200)
#   PRELOAD_IMAGES=1   load the third-party images from this host, for its
#                      platform (docker save --platform: Docker 28 or later)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export APP_DIR=$ROOT/tests/e2e/autoscale
export MAIN_COMPOSITE=e2e.autoscale::Main
export APP_OUT=$ROOT/build/e2e/autoscale-app
export JOB=autoscale
export JOB_MANIFEST=$ROOT/tests/e2e/manifests/autoscale-job.yaml
export SAB_NAME=e2e.autoscale.Main.sab
export SINK_RECORD='ASC received seq=[0-9]+ channel=[0-9]+ width=[0-9]+ run=[0-9]+'
export CLUSTER=${CLUSTER:-osstreams-e2e-autoscale}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/autoscale}
# The chart's ServiceMonitor, with the label that the test's Prometheus
# selects, and a short interval for the test.
export CHART_SET="${CHART_SET:+$CHART_SET }metrics.serviceMonitor.enabled=true metrics.serviceMonitor.interval=5s metrics.serviceMonitor.labels.release=e2e"

# shellcheck source=tests/e2e/parallel.sh
source "$ROOT/tests/e2e/parallel.sh"

# ARTIFACTS is absolute now (kind.sh).
SUMMARY=$ARTIFACTS/autoscale-summary.txt
METRICS=$ARTIFACTS/autoscale-metrics.txt
DOWNLOADS=$(realpath -m "${DOWNLOADS:-$ROOT/build/e2e-downloads}")
# Tuples per second of the source: 1 channel, then 3 (the threshold is 60).
LOW_RATE=40
HIGH_RATE=160
# Empty: from the ScaledObject (scale_bounds).
SCALE_UP_WITHIN=${SCALE_UP_WITHIN:-}
SCALE_DOWN_WITHIN=${SCALE_DOWN_WITHIN:-}
HOLD_HIGH=${HOLD_HIGH:-90}
SLACK=${SLACK:-200}
PRELOAD_IMAGES=${PRELOAD_IMAGES:-0}

# Pinned: the manifests by sha256, the images by digest.
PROMETHEUS_OPERATOR_VERSION=v0.95.2
PROMETHEUS_OPERATOR_BUNDLE_SHA256=4bc269572c7b0a6849a6933eef2843bf2a0eaa6e55eb5d7b185efe1d2dc44335
PROMETHEUS_OPERATOR_IMAGE=quay.io/prometheus-operator/prometheus-operator:v0.95.2@sha256:7986c2afa118c9dea07d01c5e1a29555824582e92f6ee8607591d1a7178acf29
PROMETHEUS_CONFIG_RELOADER_IMAGE=quay.io/prometheus-operator/prometheus-config-reloader:v0.95.2@sha256:cc74ddedad4ab1c49446971f6d51302ad4303d8660a2018af925c7f62c114304
PROMETHEUS_VERSION=v3.16.0
PROMETHEUS_IMAGE=quay.io/prometheus/prometheus:v3.16.0@sha256:9332054523223e2ddc18d8101799d54a4a8d823b030c53216f063a6c117773cd
KEDA_VERSION=2.21.1
KEDA_MANIFEST_SHA256=d348b7bb0f557a7372305f1bea9bfa3a0ae3d9da970dc4a98537c7aed2a21e2e
KEDA_IMAGE=ghcr.io/kedacore/keda:2.21.1@sha256:d09d92c0a310e3057a3c54df387b99abf2bf31352218dbe1adcb00e807886488
KEDA_METRICS_IMAGE=ghcr.io/kedacore/keda-metrics-apiserver:2.21.1@sha256:747e376b3e80dc4f72bf4f7043f47cc4cdb56f34b1aed9531789f474996e1c84

PR=$JOB-0
SCALED_OBJECT=$PR
SCALED_OBJECT_MANIFEST=$ROOT/tests/e2e/manifests/autoscale-scaledobject.yaml
# The HorizontalPodAutoscaler that KEDA makes for the ScaledObject.
KEDA_HPA=keda-hpa-$SCALED_OBJECT
PVC=autoscale-load
# The Prometheus resource: its pods' service is prometheus-operated (port
# web), which the ScaledObject queries.
PROMETHEUS=e2e
TIMELINE=$ARTIFACTS/autoscale-timeline.txt
MONITOR_PID=
OVERSHOOT=
QUERY=
TUPLES=

report() {
  echo "$*" | tee -a "$SUMMARY"
}

# Prints the output of a command (kubectl), tried again after a transient
# error: up to 5 times, 2 seconds apart; then fails with its error.
#   value=$(must COMMAND...)
must() {
  local out try
  for try in 1 2 3 4 5; do
    if out=$("$@" 2>&1); then
      echo "$out"
      return 0
    fi
    sleep 2
  done
  fail "$* failed $try times: $out"
}

# Downloads URL to $DOWNLOADS/NAME unless it is there with the checksum
# SHA256; fails if the download has another checksum.
#   fetch URL SHA256 NAME
fetch() {
  local url=$1 sum=$2 file=$DOWNLOADS/$3 got
  mkdir -p "$DOWNLOADS"
  if [ -f "$file" ] && [ "$(sha256sum "$file" | cut -d' ' -f1)" = "$sum" ]; then
    return
  fi
  log "Downloading $url"
  curl -fsSL --retry 3 --retry-delay 5 -o "$file.part" "$url" || fail "cannot download $url"
  got=$(sha256sum "$file.part" | cut -d' ' -f1)
  [ "$got" = "$sum" ] || {
    rm -f "$file.part"
    fail "$url has sha256 $got, not $sum"
  }
  mv "$file.part" "$file"
}

# Copies the manifest $1 to $2 with each image reference (after "image:" or
# "=", quoted or not, at the end of a line) of the pinned images $3...
# replaced by the pinned one (with its digest), and imagePullPolicy
# IfNotPresent. Fails if a pinned image is not in it, or if an image remains
# without a digest: the value of any "image:" (quoted or not), or a reference
# <registry>/<repository> after "=" (a flag that names an image).
pin_images() {
  local in=$1 out=$2 ref name script=() unpinned
  shift 2
  for ref in "$@"; do
    # <registry>/<repository>:<tag>, its dots escaped for sed
    name=${ref%@*}
    name=${name//./\\.}
    script+=(-e "s#\\(image:[[:space:]]*[\"']\\?\\|=\\)${name}\\([\"']\\?\\)\$#\\1${ref}\\2#")
  done
  sed "${script[@]}" -e 's#imagePullPolicy: Always$#imagePullPolicy: IfNotPresent#' "$in" > "$out"
  for ref in "$@"; do
    grep -qF "$ref" "$out" || fail "$(basename "$in") has no ${ref%@*}"
  done
  unpinned=$({
    grep -nE "^[[:space:]-]*image:[[:space:]]*[\"']?[^[:space:]\"'#]" "$out"
    grep -noE "=[\"']?[a-z0-9.-]+\.[a-z]{2,}(:[0-9]+)?/[A-Za-z0-9._/-]+(:[A-Za-z0-9._-]+)?(@sha256:[0-9a-f]{64})?" "$out"
  } | grep -v '@sha256:[0-9a-f]\{64\}' || true)
  [ -z "$unpinned" ] || fail "$(basename "$in") has images without a digest: $unpinned"
}

fetch_manifests() {
  fetch "https://github.com/prometheus-operator/prometheus-operator/releases/download/$PROMETHEUS_OPERATOR_VERSION/bundle.yaml" \
    "$PROMETHEUS_OPERATOR_BUNDLE_SHA256" "prometheus-operator-$PROMETHEUS_OPERATOR_VERSION-bundle.yaml"
  fetch "https://github.com/kedacore/keda/releases/download/v$KEDA_VERSION/keda-$KEDA_VERSION-core.yaml" \
    "$KEDA_MANIFEST_SHA256" "keda-$KEDA_VERSION-core.yaml"
  pin_images "$DOWNLOADS/prometheus-operator-$PROMETHEUS_OPERATOR_VERSION-bundle.yaml" \
    "$ARTIFACTS/prometheus-operator.yaml" "$PROMETHEUS_OPERATOR_IMAGE" "$PROMETHEUS_CONFIG_RELOADER_IMAGE"
  pin_images "$DOWNLOADS/keda-$KEDA_VERSION-core.yaml" "$ARTIFACTS/keda.yaml" \
    "$KEDA_IMAGE" "$KEDA_METRICS_IMAGE"
}

# The images the test pins, all of which must run.
pinned_images() {
  echo "$PROMETHEUS_OPERATOR_IMAGE" "$PROMETHEUS_CONFIG_RELOADER_IMAGE" "$PROMETHEUS_IMAGE" \
    "$KEDA_IMAGE" "$KEDA_METRICS_IMAGE"
}

# PRELOAD_IMAGES=1: the third-party images, pulled by this host for its own
# platform (uname -m, as kind.sh names the runtime image) and loaded into the
# node under the name <repository>@<digest>, which the kubelet asks for
# (docker save writes an index of the one platform, with another digest).
# docker save --platform needs Docker 28 or later (API 1.48).
preload_images() {
  local ref repository platform node=$CLUSTER-control-plane
  case $(uname -m) in
    x86_64 | amd64) platform=linux/amd64 ;;
    aarch64 | arm64) platform=linux/arm64 ;;
    *) fail "PRELOAD_IMAGES: no platform for $(uname -m)" ;;
  esac
  for ref in $(pinned_images); do
    log "Loading $ref ($platform) into the node"
    repository=${ref%@*}
    repository=${repository%:*}
    docker pull -q --platform "$platform" "$ref" > /dev/null
    docker save --platform "$platform" "$ref" \
      | docker exec -i "$node" ctr --namespace=k8s.io images import --platform "$platform" \
        --index-name "$repository@${ref#*@}" - > /dev/null
  done
}

install_prometheus_operator() {
  log "Installing the Prometheus Operator $PROMETHEUS_OPERATOR_VERSION"
  # Its CRDs are too large for a client-side apply.
  k apply --server-side -f "$ARTIFACTS/prometheus-operator.yaml" > "$ARTIFACTS/prometheus-operator-apply.txt"
  # Not "kubectl wait --for condition=Established": it fails at once
  # (".status.conditions accessor error: <nil> is of the type <nil>") when it
  # reads a CRD whose conditions are still null, just after its creation (a
  # local run on mod/e2e-flakes did).
  local crd
  for crd in servicemonitors.monitoring.coreos.com prometheuses.monitoring.coreos.com; do
    wait_for "the CRD $crd to be established" "$TIMEOUT" crd_established "$crd"
  done
}

# CRD $1 has the condition Established.
crd_established() {
  [ "$(k get crd "$1" -o jsonpath='{.status.conditions[?(@.type=="Established")].status}')" = True ]
}

# KEDA registers the aggregated API external.metrics.k8s.io, which answers
# once its metrics server runs: until then kubectl and helm, which discover
# every API, log errors. So it goes last, and until its API is available the
# test only waits for it with requests that need no discovery (get --raw).
install_keda() {
  log "Installing KEDA $KEDA_VERSION"
  k apply --server-side -f "$ARTIFACTS/keda.yaml" > "$ARTIFACTS/keda-apply.txt"
  wait_for "KEDA's metrics API (external.metrics.k8s.io)" "$TIMEOUT" keda_api_available
}

keda_api_available() {
  k get --raw /apis/apiregistration.k8s.io/v1/apiservices/v1beta1.external.metrics.k8s.io 2> /dev/null \
    | python3 -c '
import json, sys
conditions = json.load(sys.stdin).get("status", {}).get("conditions", [])
sys.exit(0 if any(c["type"] == "Available" and c["status"] == "True" for c in conditions) else 1)'
}

prometheus_statefulset_exists() {
  k -n monitoring get statefulset "prometheus-$PROMETHEUS" > /dev/null
}

# A Prometheus that selects the ServiceMonitors labelled release=e2e, in
# every namespace (the chart's, with CHART_SET above), and may discover their
# targets in the release's namespace, the only one that the chart's
# ServiceMonitor names (namespaceSelector): a Role there.
install_prometheus() {
  log "Creating Prometheus $PROMETHEUS_VERSION in namespace monitoring"
  k apply -f - << YAML
apiVersion: v1
kind: Namespace
metadata:
  name: monitoring
---
apiVersion: v1
kind: ServiceAccount
metadata:
  name: prometheus
  namespace: monitoring
---
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: e2e-prometheus
  namespace: $NAMESPACE
rules:
  - apiGroups: [""]
    resources: [services, endpoints, pods]
    verbs: [get, list, watch]
  - apiGroups: [discovery.k8s.io]
    resources: [endpointslices]
    verbs: [get, list, watch]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: e2e-prometheus
  namespace: $NAMESPACE
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: e2e-prometheus
subjects:
  - kind: ServiceAccount
    name: prometheus
    namespace: monitoring
---
apiVersion: monitoring.coreos.com/v1
kind: Prometheus
metadata:
  name: $PROMETHEUS
  namespace: monitoring
spec:
  image: $PROMETHEUS_IMAGE
  version: $PROMETHEUS_VERSION
  replicas: 1
  serviceAccountName: prometheus
  serviceMonitorSelector:
    matchLabels:
      release: e2e
  serviceMonitorNamespaceSelector: {}
  retention: 1h
  resources:
    requests:
      cpu: 100m
      memory: 256Mi
YAML
}

wait_for_monitoring() {
  log "Waiting for the Prometheus Operator, Prometheus and KEDA"
  k -n default rollout status deployment/prometheus-operator --timeout "${TIMEOUT}s"
  wait_for "the statefulset of Prometheus $PROMETHEUS" "$TIMEOUT" prometheus_statefulset_exists
  k -n monitoring rollout status "statefulset/prometheus-$PROMETHEUS" --timeout "${TIMEOUT}s"
  k -n keda rollout status deployment/keda-operator --timeout "${TIMEOUT}s"
  k -n keda rollout status deployment/keda-metrics-apiserver --timeout "${TIMEOUT}s"
  wait_for "KEDA's metrics API (external.metrics.k8s.io)" "$TIMEOUT" keda_api_available
  k get pods -n default -l app.kubernetes.io/name=prometheus-operator
  k get pods -n monitoring
  k get pods -n keda
  # Every container of theirs runs an image pinned by digest, and every
  # pinned image runs.
  local images unpinned ref
  images=$(must k get pods -A -o jsonpath='{range .items[*]}{.metadata.namespace}{range .spec.initContainers[*]} {.image}{end}{range .spec.containers[*]} {.image}{end}{"\n"}{end}' \
    | awk '$1 == "default" || $1 == "monitoring" || $1 == "keda" { for (i = 2; i <= NF; i++) print $i }' | sort -u)
  echo "$images"
  unpinned=$(grep -v '@sha256:[0-9a-f]\{64\}$' <<< "$images" || true)
  [ -z "$unpinned" ] || fail "images not pinned by digest: $unpinned"
  for ref in $(pinned_images); do
    grep -qxF "$ref" <<< "$images" || fail "no container runs $ref"
  done
}

# The value of the PromQL expression $1 (empty if none), from Prometheus's
# HTTP API, through the API server's service proxy.
prom_query() {
  local query
  query=$(python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1], safe=""))' "$1")
  k get --raw "/api/v1/namespaces/monitoring/services/prometheus-operated:web/proxy/api/v1/query?query=$query" \
    2> /dev/null | python3 -c '
import json, sys
result = json.load(sys.stdin)["data"]["result"]
print("%.1f" % float(result[0]["value"][1]) if result else "")' 2> /dev/null || true
}

# The query of the ScaledObject's trigger.
scaled_object_query() {
  kn get scaledobject "$SCALED_OBJECT" -o jsonpath='{.spec.triggers[0].metadata.query}'
}

# What the autoscaler last read and decided: "<metric value>/<desired width>",
# e.g. 160/3 (the value is KEDA's AverageValue: the query's value divided by
# the current width).
hpa_state() {
  kn get hpa "$KEDA_HPA" \
    -o jsonpath='{.status.currentMetrics[0].external.current.averageValue}/{.status.desiredReplicas}' 2> /dev/null
}

hpa_exists() {
  kn get hpa "$KEDA_HPA" > /dev/null
}

hpa_gone() {
  ! kn get hpa "$KEDA_HPA" > /dev/null 2>&1
}

# The autoscaler read the metric: KEDA's HorizontalPodAutoscaler is able to
# scale (ScalingActive) and has a current value.
hpa_reads_metric() {
  [ "$(kn get hpa "$KEDA_HPA" -o jsonpath='{.status.conditions[?(@.type=="ScalingActive")].status}')" = True ] \
    && [ -n "$(kn get hpa "$KEDA_HPA" -o jsonpath='{.status.currentMetrics[0].external.current.averageValue}')" ]
}

# The query's value is at least $1 (Prometheus has enough of the source's
# metric).
query_at_least() {
  local value
  value=$(prom_query "$QUERY")
  [ -n "$value" ] && python3 -c 'import sys; sys.exit(0 if float(sys.argv[1]) >= float(sys.argv[2]) else 1)' "$value" "$1"
}

spec_width() {
  kn get streamspr "$PR" -o jsonpath='{.spec.width}'
}

# The job runs width $1: spec.width and status.width are $1, and the job is
# Submitted; or spec.width went past $2 (default $1), which OVERSHOOT then
# says.
width_reached() {
  local width=$1 max=${2:-$1} state spec status job
  state=$(kn get streamspr "$PR" -o jsonpath='{.spec.width}/{.status.width}') || return 1
  spec=${state%/*}
  status=${state#*/}
  if [ -n "$spec" ] && [ "$spec" -gt "$max" ]; then
    OVERSHOOT="the autoscaler set the width to $spec, more than $max ($(hpa_state))"
    return 0
  fi
  job=$(kn get streamsjob "$JOB" -o jsonpath='{.spec.status}')
  [ "$spec" = "$width" ] && [ "$status" = "$width" ] && [ "$job" = Submitted ]
}

# Waits until the job runs width $1 (within $2 seconds), never past $3.
wait_for_width() {
  OVERSHOOT=
  wait_for "the autoscaler to change the width to $1" "$2" width_reached "$1" "$3"
  [ -z "$OVERSHOOT" ] || fail "$OVERSHOOT"
}

# The width stays $1 for $2 seconds.
hold_width() {
  local width=$1 end=$((SECONDS + $2)) spec
  log "Checking that the width stays $width for $2 seconds"
  while [ "$SECONDS" -lt "$end" ]; do
    spec=$(must spec_width)
    [ "$spec" = "$width" ] || fail "the width changed to $spec (autoscaler: $(hpa_state))"
    sleep 5
  done
}

# The query reads at least $1 and less than $2.
query_between() {
  local value
  value=$(prom_query "$QUERY")
  [ -n "$value" ] && python3 -c '
import sys
v, low, high = map(float, sys.argv[1:])
sys.exit(0 if low <= v < high else 1)' "$value" "$1" "$2"
}

# The width the autoscaler wants.
hpa_desired() {
  kn get hpa "$KEDA_HPA" -o jsonpath='{.status.desiredReplicas}'
}

# Seconds the width may take to follow the load, unless SCALE_UP_WITHIN and
# SCALE_DOWN_WITHIN say: the query's range (the rate ramps over it), down the
# scale-down stabilization window too, and 90 seconds for each of the two
# steps the width may take (1 to 2 to 3, 3 to 2 to 1): the autoscaler's
# period (15 seconds), the job's resubmission and the PEs' restart.
scale_bounds() {
  local range unit window
  read -r range unit < <(sed -n 's/.*\[\([0-9][0-9]*\)\([smh]\)\].*/\1 \2/p' <<< "$QUERY") || true
  [ -n "$range" ] || fail "no range in the query $QUERY"
  case $unit in
    m) range=$((range * 60)) ;;
    h) range=$((range * 3600)) ;;
  esac
  window=$(must kn get scaledobject "$SCALED_OBJECT" \
    -o jsonpath='{.spec.advanced.horizontalPodAutoscalerConfig.behavior.scaleDown.stabilizationWindowSeconds}')
  SCALE_UP_WITHIN=${SCALE_UP_WITHIN:-$((range + 2 * 90))}
  SCALE_DOWN_WITHIN=${SCALE_DOWN_WITHIN:-$((range + ${window:-300} + 2 * 90))}
  echo "query range ${range}s, scale-down window ${window:-300}s: up within ${SCALE_UP_WITHIN}s, down within ${SCALE_DOWN_WITHIN}s"
}

# Writes the rate $1 to the file that the source reads, from a PE container
# (they all mount the claim on /data), and reads it back.
write_rate() {
  local pod
  pod=$(kn get pods -l "$PE_SELECTOR" --field-selector=status.phase=Running \
    -o jsonpath='{.items[0].metadata.name}' 2> /dev/null) || return 1
  [ -n "$pod" ] || return 1
  [ "$(kn exec "$pod" -c pe -- bash -c "echo $1 > /data/rate.new && mv /data/rate.new /data/rate && cat /data/rate" \
    2> /dev/null)" = "$1" ]
}

set_load() {
  log "Load: $1 tuples per second"
  echo "$1" > "$ARTIFACTS/load"
  wait_for "the rate file to say $1" "$TIMEOUT" write_rate "$1"
}

phase() {
  echo "$1" > "$ARTIFACTS/phase"
}

# Every 5 seconds, a line of the timeline: the phase, the load, the value of
# the ScaledObject's query, the autoscaler's metric and desired width, the
# region's spec.width/status.width, the job's status/generation and the
# running PE pods.
monitor() {
  local start=$SECONDS
  set +e
  while true; do
    printf '%s t=%ss phase=%s load=%s query=%s hpa=%s width=%s job=%s pe_pods=%s\n' \
      "$(date +%H:%M:%S)" "$((SECONDS - start))" "$(cat "$ARTIFACTS/phase" 2> /dev/null)" \
      "$(cat "$ARTIFACTS/load" 2> /dev/null)" "$(prom_query "$QUERY")" "$(hpa_state)" \
      "$(kn get streamspr "$PR" -o jsonpath='{.spec.width}/{.status.width}' 2> /dev/null)" \
      "$(kn get streamsjob "$JOB" -o jsonpath='{.spec.status}/{.spec.generationId}' 2> /dev/null)" \
      "$(kn get pods -l "$PE_SELECTOR" --field-selector=status.phase=Running -o name 2> /dev/null | wc -l)" \
      >> "$TIMELINE"
    sleep 5
  done
}

start_monitor() {
  monitor &
  MONITOR_PID=$!
}

stop_monitor() {
  if [ -n "$MONITOR_PID" ]; then
    kill "$MONITOR_PID" 2> /dev/null || true
    wait "$MONITOR_PID" 2> /dev/null || true
    MONITOR_PID=
  fi
}

# The sink's tuples of the job's current generation (its pod's log), by run
# of the source: "run=<run> tuples=<n> max_seq=<m> duplicates=<d>
# missing=<seqs from 0 to m - SLACK not printed> checked=<m - SLACK + 1>",
# and a last line "other_width=<tuples tagged with another width than $1>".
tuple_report() {
  pe_sink_records \
    | awk -v slack="$SLACK" -v w="width=$1" '
      {
        split($3, s, "="); split($6, r, "=")
        seq = s[2] + 0; run = r[2]
        n[run]++
        if ((run, seq) in seen) dup[run]++; else seen[run, seq] = 1
        if (!(run in top) || seq > top[run]) top[run] = seq
        if ($5 != w) other++
      }
      END {
        for (run in n) {
          missing = 0
          checked = top[run] - slack + 1
          if (checked < 0) checked = 0
          for (i = 0; i < checked; i++) if (!((run, i) in seen)) missing++
          printf "run=%s tuples=%d max_seq=%d duplicates=%d missing=%d checked=%d\n", run, n[run], top[run], dup[run], missing, checked
        }
        printf "other_width=%d\n", other
      }'
}

# The sink printed every tuple of the source's runs in this generation once
# (none missing but the last SLACK of a run), all tagged with width $1.
check_tuples() {
  local width=$1 out line try
  # Again after a transient error of kubectl logs.
  for try in 1 2 3 4 5; do
    out=$(tuple_report "$width")
    grep -q '^run=' <<< "$out" && break
    sleep 3
  done
  echo "$out"
  grep -q '^run=' <<< "$out" \
    || fail "no tuple of the sink in the PEs' logs: $(kn logs -l "$PE_SELECTOR" -c pe --tail=2 2>&1 | tail -n 4)"
  while read -r line; do
    case $line in
      run=*)
        [[ $line =~ \ duplicates=0\ missing=0\ checked=[1-9] ]] || fail "the sink's tuples of a run: $line"
        ;;
      other_width=*)
        [ "$line" = other_width=0 ] || fail "the sink printed tuples of another width than $width: $line"
        ;;
    esac
  done <<< "$out"
  TUPLES=$(grep '^run=' <<< "$out" | awk '{ printf "%s%s", sep, $0; sep = "; " }')
}

# The sink printed tuple $1 of the source's latest run, at least.
run_printed() {
  [ "$(tuple_report 0 | awk -F'[ =]' '$1 == "run" && $6 + 0 > m { m = $6 + 0 } END { print m + 0 }')" -ge "$1" ]
}

# The widths of the timeline (spec.width) in phase $1, one per line.
timeline_widths() {
  awk -v p="phase=$1" '$3 == p { split($7, w, "[=/]"); if (w[2] != "") print w[2] }' "$TIMELINE"
}

# In the timeline, with at least 6 samples of each phase: the width stays 1
# in phase low, goes from 1 to 3 and only up in phase up, from 3 to 1 and only
# down in phase down, and never past 3. Prints the widths each phase went
# through.
check_timeline() {
  local p widths n sorted first last expect
  for p in low up down; do
    widths=$(timeline_widths "$p" | paste -sd' ' -)
    n=$(wc -w <<< "$widths")
    [ "$n" -ge 6 ] || fail "the timeline has $n samples of phase $p, not 6"
    first=${widths%% *}
    last=${widths##* }
    case $p in
      low)
        sorted=$widths
        expect="1 1"
        ;;
      up)
        sorted=$(timeline_widths "$p" | sort -s -n | paste -sd' ' -)
        expect="1 3"
        ;;
      down)
        sorted=$(timeline_widths "$p" | sort -s -rn | paste -sd' ' -)
        expect="3 1"
        ;;
    esac
    [ "$first $last" = "$expect" ] && [ "$sorted" = "$widths" ] \
      || fail "phase $p: widths $(timeline_widths "$p" | uniq | paste -sd' ' -), expected from ${expect% *} to ${expect#* }, one way"
    echo "phase $p: widths $(timeline_widths "$p" | uniq | paste -sd' ' -) ($n samples)"
  done
  local max
  max=$(awk '{ split($7, w, "[=/]"); if (w[2] > m) m = w[2] } END { print m + 0 }' "$TIMELINE")
  [ "$max" -le 3 ] || fail "the width reached $max"
}

# The samples of phase low before the autoscaler had a value of the metric
# (KEDA's query empty: Prometheus had no rate yet).
samples_without_metric() {
  awk '$3 == "phase=low" { split($6, h, "[=/]"); if (h[2] == "") n++ } END { print n + 0 }' "$TIMELINE"
}

run_autoscaled_job() {
  local start secs generation
  rm -f "$SUMMARY" "$METRICS" "$TIMELINE"
  phase low
  echo "$LOW_RATE" > "$ARTIFACTS/load"

  log "Creating the persistent volume claim $PVC for the rate file"
  kn apply -f - << YAML
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: $PVC
spec:
  accessModes: [ReadWriteOnce]
  resources:
    requests:
      storage: 16Mi
YAML

  log "Submitting job $JOB (the source starts with $LOW_RATE tuples per second)"
  kn apply -f "$JOB_MANIFEST"
  wait_for "parallel region $PR" "$TIMEOUT" pr_exists
  check_width 1 0
  set_load "$LOW_RATE"

  log "ScaledObject $SCALED_OBJECT"
  sed "s/namespace=\"streams\"/namespace=\"$NAMESPACE\"/" "$SCALED_OBJECT_MANIFEST" | kn apply -f -
  QUERY=$(must scaled_object_query)
  echo "query: $QUERY"
  scale_bounds
  wait_for "KEDA's HorizontalPodAutoscaler $KEDA_HPA" "$TIMEOUT" hpa_exists
  start_monitor

  # 1. Low load. Until Prometheus has a rate (two scrapes of the source), the
  # query is empty: with ignoreNullValues false, KEDA answers the autoscaler
  # with an error, and the autoscaler keeps the width. Then a minute of the
  # metric: the query's range.
  wait_for "the query to reach $((LOW_RATE * 3 / 4)) tuples per second" "$TIMEOUT" \
    query_at_least $((LOW_RATE * 3 / 4))
  wait_for "the autoscaler to read the metric" "$TIMEOUT" hpa_reads_metric
  sleep 20
  [ "$(must spec_width)" = 1 ] || fail "the width is $(spec_width) at low load"
  [ "$(must hpa_desired)" = 1 ] || fail "the autoscaler wants $(hpa_state) at low load"
  query_between $((LOW_RATE * 3 / 4)) 60 || fail "the query reads $(prom_query "$QUERY") at low load"
  check_tuples 1
  report "1. load $LOW_RATE/s: query $(prom_query "$QUERY"), autoscaler $(hpa_state) (value per channel/desired width), width 1; $(samples_without_metric) samples of the timeline without a metric, $(kn get events --field-selector "involvedObject.name=$KEDA_HPA,reason=FailedGetExternalMetric" -o name 2> /dev/null | wc -l) FailedGetExternalMetric events, the width held; tuples: $TUPLES"

  # 2. High load.
  phase up
  set_load "$HIGH_RATE"
  start=$SECONDS
  wait_for_width 3 "$SCALE_UP_WITHIN" 3
  secs=$((SECONDS - start))
  generation=$(must job_generation)
  check_width 3 "$generation"
  hold_width 3 "$HOLD_HIGH"
  # The load holds the width: more than 2 channels' worth.
  wait_for "the query to read more than 120 tuples per second" 30 query_between 120 100000
  check_tuples 3
  report "2. load $HIGH_RATE/s: width 3 after ${secs}s (generation $generation), held ${HOLD_HIGH}s; query $(prom_query "$QUERY"), autoscaler $(hpa_state); tuples: $TUPLES"

  # 3. Low load again: the load narrows the region, which a missing metric
  # cannot (ignoreNullValues false): the query reads less than 1 channel's
  # worth, and the load once it has a minute of the new generation.
  phase down
  set_load "$LOW_RATE"
  start=$SECONDS
  wait_for_width 1 "$SCALE_DOWN_WITHIN" 3
  secs=$((SECONDS - start))
  query_between 0 60 || fail "width 1, but the query reads '$(prom_query "$QUERY")'"
  generation=$(must job_generation)
  check_width 1 "$generation"
  wait_for "the query to read $((LOW_RATE * 3 / 4)) to 60 tuples per second" "$TIMEOUT" \
    query_between $((LOW_RATE * 3 / 4)) 60
  [ "$(must hpa_desired)" = 1 ] || fail "the autoscaler wants $(hpa_state) at low load"
  wait_for "the sink to print 800 tuples of the source's run" "$TIMEOUT" run_printed 800
  check_tuples 1
  report "3. load $LOW_RATE/s: width 1 after ${secs}s (generation $generation); query $(prom_query "$QUERY"), autoscaler $(hpa_state); tuples: $TUPLES"
  phase end
  sleep 5
  stop_monitor
  check_timeline | tee -a "$SUMMARY"

  kn get events --field-selector "involvedObject.kind=HorizontalPodAutoscaler,involvedObject.name=$KEDA_HPA" \
    --sort-by=.lastTimestamp | tee "$ARTIFACTS/autoscaler-events.txt"
  kn get events --field-selector "involvedObject.kind=ParallelRegion,involvedObject.name=$PR" \
    --sort-by=.lastTimestamp | tee "$ARTIFACTS/region-events.txt"
  mkdir -p "$ARTIFACTS"
  kn logs -l "$PE_SELECTOR" -c pe --tail=-1 --prefix > "$ARTIFACTS/pe-logs.txt" 2>&1 || true
  kn logs "deployment/$RELEASE" -c controller > "$ARTIFACTS/controller.log" 2>&1 || true
  log "Summary"
  cat "$SUMMARY"

  log "Deleting the ScaledObject and job $JOB"
  kn delete scaledobject "$SCALED_OBJECT" --wait=true --timeout "${TIMEOUT}s"
  wait_for "KEDA to delete its HorizontalPodAutoscaler" "$TIMEOUT" hpa_gone
  kn delete streamsjob "$JOB" --wait=true --timeout "${TIMEOUT}s"
  wait_for "the PE pods to be deleted" "$TIMEOUT" pes_running 0
  [ -z "$(kn get streamspes -o name)" ] || fail "processing elements left after the job was deleted"
  wait_for "the parallel region to be deleted" "$TIMEOUT" pr_gone
  kn delete pvc "$PVC" --wait=true --timeout "${TIMEOUT}s"
}

# What the autoscaler saw, for a failed run.
autoscale_diagnostics() {
  local dir=$ARTIFACTS/diagnostics
  mkdir -p "$dir"
  k version > /dev/null 2>&1 || return 0
  kn get scaledobjects,hpa -o yaml > "$dir/autoscaler.yaml" 2>&1 || true
  kn describe hpa > "$dir/hpa-describe.txt" 2>&1 || true
  k -n keda logs deployment/keda-operator > "$dir/logs-keda-operator.txt" 2>&1 || true
  k -n keda logs deployment/keda-metrics-apiserver > "$dir/logs-keda-metrics-apiserver.txt" 2>&1 || true
  k -n default logs deployment/prometheus-operator > "$dir/logs-prometheus-operator.txt" 2>&1 || true
  k -n monitoring get all,prometheus,servicemonitors -A -o wide > "$dir/monitoring.txt" 2>&1 || true
  k get --raw "/api/v1/namespaces/monitoring/services/prometheus-operated:web/proxy/api/v1/targets" \
    > "$dir/prometheus-targets.json" 2>&1 || true
  echo "--- timeline (last 20 lines)"
  tail -n 20 "$TIMELINE" 2> /dev/null || true
  echo "--- autoscaler"
  kn describe hpa 2>&1 | tail -n 30 || true
}

autoscale_cleanup() {
  local rc=$?
  set +e
  stop_monitor
  if [ "$rc" -ne 0 ]; then
    autoscale_diagnostics
  fi
  (exit "$rc")
  cleanup
}

main() {
  mkdir -p "$ARTIFACTS"
  trap autoscale_cleanup EXIT
  for tool in docker "$KIND" "$KUBECTL" "$HELM" curl sha256sum python3; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  fetch_manifests
  build_sab
  create_cluster
  if [ "$PRELOAD_IMAGES" = 1 ]; then
    preload_images
  fi
  # The chart's ServiceMonitor needs the CRDs of the Prometheus Operator;
  # KEDA goes last (install_keda).
  install_prometheus_operator
  install_chart
  upload_bundle
  install_prometheus
  install_keda
  wait_for_monitoring
  run_autoscaled_job
  check_controller_log
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
