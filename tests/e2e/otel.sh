#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# End-to-end test of telemetry (OpenTelemetry), as docs/modernization/
# KUBERNETES.md (Telemetry) describes it: the chart's telemetry on, the
# controller sends its traces and metrics to an OpenTelemetry Collector over
# OTLP/HTTP with TLS, with an Authorization header from a secret; the
# collector scrapes the PEs' Prometheus metrics and reads the pods' logs.
#
# The collector (opentelemetry-collector-contrib, pinned by digest) runs in
# the namespace otel: an OTLP/HTTP receiver with TLS (a CA and a certificate
# the test makes with openssl) that wants a bearer token (bearertokenauth),
# a Prometheus receiver that scrapes the PE pods of the release's namespace
# (Kubernetes service discovery), a filelog receiver of their logs, and file
# exporters that a sidecar (busybox) reads. The chart gets the endpoint, the
# CA (a config map) and the headers (a secret: Authorization=Bearer%20<token>).
#
# The job, tests/e2e/manifests/otel-job.yaml (the application of kind.sh, two
# PEs), has a submission-time value and a secret of restricted properties.
# Once it runs, the collector must have:
#
#  1. the span of its submission (streams.job.submit), with the job's name and
#     ID (as the Job has it), ended Submitted, from the service
#     osstreams-controller with the k8s.* attributes of the controller's pod;
#  2. the launch of each PE (streams.pe.launch), a child of the submission,
#     and the creation of its pod (a CLIENT span of the Kubernetes API), a
#     child of the launch;
#  3. a request of a PE to the controller's REST API (its connectivity, its
#     name service) whose span is a child of the PE's launch: the PE sent the
#     launch's trace context;
#  4. the controller's metrics (the durations of the REST and Kubernetes API
#     requests and of the submission, the launches) and the PEs' metrics
#     (pe_input_n_tuples_processed above 0, scraped);
#  5. the logs of the controller and of the sink's PE (filelog);
#  6. from a second job, that of tests/e2e/consistent.sh (a periodic and an
#     operator-driven consistent region, checkpoints on a claim), the spans
#     of its consistent region operator (osstreams-consistent-region-operator,
#     with its pod and job as resource attributes): checkpoints from the
#     drain to processing, and the transitions as their children; the
#     operator's deployment gets the headers from the secret, by reference,
#     and the collector's CA;
#
# and nothing it has (traces, metrics, logs) may hold the bundle repository's
# password, the REST API's tokens (the instance's and the job's), the
# collector's bearer token or an Authorization header, a private key of the
# release's secrets, the job's submission-time value or its restricted
# properties. The bearer token must be in no resource of the namespace but its
# secret, and in no log. The summary is $ARTIFACTS/otel-summary.txt, what the
# collector received $ARTIFACTS/otel/.
#
# Usage: tests/e2e/otel.sh
#
# Needs what kind.sh needs, and openssl and python3. The kind node pulls the
# collector's and busybox's images, or with PRELOAD_IMAGES=1 this host pulls
# them and loads them into the node (for hosts whose kind nodes cannot reach
# Docker Hub).
#
# Environment: as kind.sh (RUNTIME_IMAGE, SAB, CLUSTER (default
# osstreams-e2e-otel), KIND_NODE_IMAGE, NAMESPACE, POD_SECURITY, ARTIFACTS
# (default build/e2e/otel), KEEP, TIMEOUT, CHART_SET, DATA_TLS), and
#   CR_SAB             prebuilt bundle of e2e.consistent::Main (consistent.sh
#                      compiles it into build/e2e/consistent-app); built with
#                      sc when empty
#   OTEL_NAMESPACE     the collector's namespace (default otel)
#   PRELOAD_IMAGES=1   load the collector's images from this host
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)

export JOB=otel
export JOB_MANIFEST=$ROOT/tests/e2e/manifests/otel-job.yaml
export CLUSTER=${CLUSTER:-osstreams-e2e-otel}
export ARTIFACTS=${ARTIFACTS:-$ROOT/build/e2e/otel}
OTEL_NAMESPACE=${OTEL_NAMESPACE:-otel}
COLLECTOR=otel-collector
ENDPOINT=https://$COLLECTOR.$OTEL_NAMESPACE.svc:4318
# The chart's telemetry: the collector above, its CA, the headers from a
# secret; metrics every 5 seconds for the test.
export CHART_SET="${CHART_SET:+$CHART_SET }telemetry.enabled=true telemetry.otlp.endpoint=$ENDPOINT telemetry.otlp.headers.secret=otel-auth telemetry.otlp.ca.configMap=otel-ca telemetry.metrics.exportInterval=5s telemetry.resourceAttributes.deployment\\.environment\\.name=e2e"

# shellcheck source=tests/e2e/kind.sh
source "$ROOT/tests/e2e/kind.sh"

# Pinned by digest (the index of the multi-platform image).
COLLECTOR_IMAGE=docker.io/otel/opentelemetry-collector-contrib:0.167.0@sha256:f563e1c93442c64c14b6922c9ec92ef611b74af509987e17014e685d64f2b8d0
READER_IMAGE=docker.io/library/busybox:1.38.0@sha256:850f8d5ddea5167d5818f023fbbf809d9dcffc9d3c844e597e26b27b401ab7d5
PRELOAD_IMAGES=${PRELOAD_IMAGES:-0}
OPENSSL=${OPENSSL:-openssl}
SUMMARY=$ARTIFACTS/otel-summary.txt
EXPORTED=$ARTIFACTS/otel
CHECK=$ARTIFACTS/otel-check.py
# The collector's bearer token and the restricted property: random, never
# written to the artifacts.
SECRETS_DIR=$(mktemp -d)
BEARER_TOKEN=$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | cut -c 1-32)
RESTRICTED_VALUE=otel-restricted-$(head -c 48 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | cut -c 1-24)
SUBMISSION_VALUE=$(awk '/otelMarker:/ { print $2 }' "$JOB_MANIFEST")
# The job with consistent regions, as tests/e2e/consistent.sh runs it.
CR_SAB=${CR_SAB:+$(realpath -m "$CR_SAB")}
CR_JOB=cr
CR_MANIFEST=$ROOT/tests/e2e/manifests/consistent-job.yaml
CR_SAB_NAME=e2e.consistent.Main.sab
CR_PVC=cr-checkpoints
CRO=$CR_JOB-consistent-region-operator

report() {
  echo "$*" | tee -a "$SUMMARY"
}

ko() { k -n "$OTEL_NAMESPACE" "$@"; }

# PRELOAD_IMAGES=1: the collector's images, pulled by this host for its own
# platform and loaded into the node under the name <repository>@<digest>,
# which the kubelet asks for (as tests/e2e/autoscale.sh does).
preload_images() {
  local ref repository platform node=$CLUSTER-control-plane
  case $(uname -m) in
    x86_64 | amd64) platform=linux/amd64 ;;
    aarch64 | arm64) platform=linux/arm64 ;;
    *) fail "PRELOAD_IMAGES: no platform for $(uname -m)" ;;
  esac
  for ref in "$COLLECTOR_IMAGE" "$READER_IMAGE"; do
    log "Loading $ref ($platform) into the node"
    repository=${ref%@*}
    repository=${repository%:*}
    docker pull -q --platform "$platform" "$ref" > /dev/null
    docker save --platform "$platform" "$ref" \
      | docker exec -i "$node" ctr --namespace=k8s.io images import --platform "$platform" \
        --index-name "$repository@${ref#*@}" - > /dev/null
  done
}

# The collector's CA and certificate (the names of its service), made here.
make_certificates() {
  local dir=$SECRETS_DIR/pki host=$COLLECTOR.$OTEL_NAMESPACE
  mkdir -p "$dir"
  "$OPENSSL" req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 2 \
    -subj "/CN=otel-e2e-ca" -keyout "$dir/ca.key" -out "$dir/ca.crt" 2> /dev/null
  "$OPENSSL" req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes \
    -subj "/CN=$host.svc" -keyout "$dir/tls.key" -out "$dir/tls.csr" 2> /dev/null
  printf 'subjectAltName=DNS:%s,DNS:%s.svc,DNS:%s.svc.cluster.local\nextendedKeyUsage=serverAuth\n' \
    "$host" "$host" "$host" > "$dir/ext.cnf"
  "$OPENSSL" x509 -req -in "$dir/tls.csr" -CA "$dir/ca.crt" -CAkey "$dir/ca.key" \
    -CAcreateserial -days 2 -extfile "$dir/ext.cnf" -out "$dir/tls.crt" 2> /dev/null
}

collector_config() {
  cat << EOF
extensions:
  health_check:
    endpoint: 0.0.0.0:13133
  # OTLP requests must carry "Authorization: Bearer <token>".
  bearertokenauth:
    filename: /etc/otel/auth/token
receivers:
  otlp:
    protocols:
      http:
        endpoint: 0.0.0.0:4318
        tls:
          cert_file: /etc/otel/tls/tls.crt
          key_file: /etc/otel/tls/tls.key
        auth:
          authenticator: bearertokenauth
  # The PEs' Prometheus metrics (port 9696), as KUBERNETES.md (Telemetry)
  # documents it: the PE pods of the namespace, their pod, namespace and node
  # as labels, the Streams job's label (job) as streams_job.
  prometheus:
    config:
      scrape_configs:
        - job_name: osstreams-pe
          scrape_interval: 5s
          kubernetes_sd_configs:
            - role: pod
              namespaces:
                names: [$NAMESPACE]
              selectors:
                - role: pod
                  label: app=streams,svc=pe
          relabel_configs:
            - source_labels: [__meta_kubernetes_pod_container_name]
              regex: pe
              action: keep
            - source_labels: [__meta_kubernetes_pod_container_init]
              regex: "true"
              action: drop
            - source_labels: [__meta_kubernetes_pod_ip]
              regex: (.+)
              replacement: \$\$1:9696
              target_label: __address__
            - source_labels: [__meta_kubernetes_namespace]
              target_label: k8s_namespace_name
            - source_labels: [__meta_kubernetes_pod_name]
              target_label: k8s_pod_name
            - source_labels: [__meta_kubernetes_pod_node_name]
              target_label: k8s_node_name
          metric_relabel_configs:
            - source_labels: [exported_job]
              target_label: streams_job
            - regex: exported_job
              action: labeldrop
  # The pods' logs, on the node.
  filelog:
    include: [/var/log/pods/${NAMESPACE}_*/*/*.log]
    include_file_path: true
    start_at: beginning
    operators:
      - type: container
processors:
  batch:
    timeout: 2s
exporters:
  file/traces:
    path: /data/traces.json
  file/metrics:
    path: /data/metrics.json
  file/logs:
    path: /data/logs.json
service:
  extensions: [health_check, bearertokenauth]
  pipelines:
    traces:
      receivers: [otlp]
      processors: [batch]
      exporters: [file/traces]
    metrics:
      receivers: [otlp, prometheus]
      processors: [batch]
      exporters: [file/metrics]
    logs:
      receivers: [otlp, filelog]
      processors: [batch]
      exporters: [file/logs]
EOF
}

collector_manifest() {
  cat << EOF
apiVersion: v1
kind: ServiceAccount
metadata:
  name: $COLLECTOR
  namespace: $OTEL_NAMESPACE
---
# Kubernetes service discovery of the PE pods in the release's namespace.
apiVersion: rbac.authorization.k8s.io/v1
kind: Role
metadata:
  name: $COLLECTOR
  namespace: $NAMESPACE
rules:
  - apiGroups: [""]
    resources: [pods]
    verbs: [get, list, watch]
---
apiVersion: rbac.authorization.k8s.io/v1
kind: RoleBinding
metadata:
  name: $COLLECTOR
  namespace: $NAMESPACE
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: Role
  name: $COLLECTOR
subjects:
  - kind: ServiceAccount
    name: $COLLECTOR
    namespace: $OTEL_NAMESPACE
---
apiVersion: v1
kind: Service
metadata:
  name: $COLLECTOR
  namespace: $OTEL_NAMESPACE
spec:
  selector:
    app: $COLLECTOR
  ports:
    - name: otlp-http
      port: 4318
      targetPort: 4318
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: $COLLECTOR
  namespace: $OTEL_NAMESPACE
spec:
  replicas: 1
  selector:
    matchLabels:
      app: $COLLECTOR
  template:
    metadata:
      labels:
        app: $COLLECTOR
      annotations:
        # A new configuration rolls the collector (a cluster reused).
        config-sha256: "$(collector_config | sha256sum | cut -d' ' -f1)"
    spec:
      serviceAccountName: $COLLECTOR
      containers:
        - name: collector
          image: $COLLECTOR_IMAGE
          imagePullPolicy: IfNotPresent
          args: [--config=/etc/otel/config/config.yaml]
          # It reads the pods' logs on the node, which only root may.
          securityContext:
            runAsUser: 0
          ports:
            - containerPort: 4318
          readinessProbe:
            httpGet:
              path: /
              port: 13133
            periodSeconds: 3
          volumeMounts:
            - {name: config, mountPath: /etc/otel/config, readOnly: true}
            - {name: tls, mountPath: /etc/otel/tls, readOnly: true}
            - {name: auth, mountPath: /etc/otel/auth, readOnly: true}
            - {name: data, mountPath: /data}
            - {name: pods, mountPath: /var/log/pods, readOnly: true}
        # What the collector exported, for the test to read.
        - name: reader
          image: $READER_IMAGE
          imagePullPolicy: IfNotPresent
          command: [sh, -c, "exec sleep 2147483647"]
          volumeMounts:
            - {name: data, mountPath: /data, readOnly: true}
      volumes:
        - name: config
          configMap:
            name: $COLLECTOR
        - name: tls
          secret:
            secretName: $COLLECTOR-tls
        - name: auth
          secret:
            secretName: $COLLECTOR-auth
        - name: data
          emptyDir: {}
        - name: pods
          hostPath:
            path: /var/log/pods
EOF
}

install_collector() {
  log "Installing the OpenTelemetry Collector ${COLLECTOR_IMAGE%@*} in namespace $OTEL_NAMESPACE"
  k create namespace "$OTEL_NAMESPACE" --dry-run=client -o yaml | k apply -f -
  k create namespace "$NAMESPACE" --dry-run=client -o yaml | k apply -f -
  make_certificates
  ko create secret tls "$COLLECTOR-tls" --cert "$SECRETS_DIR/pki/tls.crt" \
    --key "$SECRETS_DIR/pki/tls.key" --dry-run=client -o yaml | k apply -f - > /dev/null
  printf '%s' "$BEARER_TOKEN" > "$SECRETS_DIR/token"
  ko create secret generic "$COLLECTOR-auth" --from-file=token="$SECRETS_DIR/token" \
    --dry-run=client -o yaml | k apply -f - > /dev/null
  collector_config > "$ARTIFACTS/otel-collector-config.yaml"
  ko create configmap "$COLLECTOR" --from-file=config.yaml="$ARTIFACTS/otel-collector-config.yaml" \
    --dry-run=client -o yaml | k apply -f - > /dev/null
  collector_manifest > "$ARTIFACTS/otel-collector.yaml"
  k apply -f "$ARTIFACTS/otel-collector.yaml"
  ko rollout status "deployment/$COLLECTOR" --timeout "${TIMEOUT}s"
  local running
  running=$(ko get pods -l "app=$COLLECTOR" -o jsonpath='{.items[0].status.containerStatuses[*].imageID}')
  for ref in "$COLLECTOR_IMAGE" "$READER_IMAGE"; do
    grep -qF "${ref#*@}" <<< "$running" || fail "the collector's pod does not run $ref: $running"
  done

  log "The release's settings of telemetry: the CA (config map otel-ca), the headers (secret otel-auth)"
  kn create configmap otel-ca --from-file=ca.crt="$SECRETS_DIR/pki/ca.crt" \
    --dry-run=client -o yaml | k apply -f - > /dev/null
  # OTEL_EXPORTER_OTLP_HEADERS: key=value, the value percent-encoded.
  printf 'Authorization=Bearer%%20%s' "$BEARER_TOKEN" > "$SECRETS_DIR/headers"
  kn create secret generic otel-auth --from-file=headers="$SECRETS_DIR/headers" \
    --dry-run=client -o yaml | k apply -f - > /dev/null
  printf '%s' "$RESTRICTED_VALUE" > "$SECRETS_DIR/restricted"
  kn create secret generic otel-restricted --from-file=password="$SECRETS_DIR/restricted" \
    --dry-run=client -o yaml | k apply -f - > /dev/null
}

# Copies what the collector exported to $EXPORTED (a line cut by a write in
# progress is skipped by the checks). A file that cannot be read (the reader
# restarts, the exporter has not written it yet) is tried again; then the
# step fails, and the previous copy stays: never an empty file in its place,
# which a check would pass.
fetch_exported() {
  mkdir -p "$EXPORTED"
  local f _
  for f in traces metrics logs; do
    for _ in 1 2 3 4 5 6; do
      if ko exec "deployment/$COLLECTOR" -c reader -- cat "/data/$f.json" > "$EXPORTED/$f.json.part" 2> /dev/null; then
        mv "$EXPORTED/$f.json.part" "$EXPORTED/$f.json"
        continue 2
      fi
      sleep 5
    done
    rm -f "$EXPORTED/$f.json.part"
    echo "cannot read /data/$f.json of the collector" >&2
    return 1
  done
}

write_check() {
  cat > "$CHECK" << 'PY'
"""What the collector received (OTLP JSON lines of its file exporters):
python3 otel-check.py DIR JOB JOB_ID MODE [report], MODE ready (exit 0 once
the job's telemetry arrived; report: print it, exit 1 with what is missing),
operator (the same of the consistent region operator of JOB) or leaks (lines
"<what>\t<value>" on stdin; exit 1 if a value is in the files)."""
import json, os, sys

directory, job, job_id, mode = sys.argv[1:5]
if mode == "report":
    mode, verbose = "ready", True
else:
    verbose = len(sys.argv) > 5 and sys.argv[5] == "report"


def lines(name):
    path = os.path.join(directory, name + ".json")
    if not os.path.exists(path):
        return
    with open(path) as f:
        for line in f:
            try:
                yield json.loads(line)
            except ValueError:
                pass  # a line the collector was writing


def attrs(items):
    out = {}
    for a in items or []:
        v = a.get("value", {})
        for k in ("stringValue", "intValue", "doubleValue", "boolValue"):
            if k in v:
                out[a["key"]] = v[k]
    return out


spans = []
for doc in lines("traces"):
    for rs in doc.get("resourceSpans", []):
        resource = attrs(rs.get("resource", {}).get("attributes"))
        for ss in rs.get("scopeSpans", []):
            for s in ss.get("spans", []):
                s["_resource"] = resource
                s["_attrs"] = attrs(s.get("attributes"))
                spans.append(s)
metrics = []
for doc in lines("metrics"):
    for rm in doc.get("resourceMetrics", []):
        resource = attrs(rm.get("resource", {}).get("attributes"))
        for sm in rm.get("scopeMetrics", []):
            for m in sm.get("metrics", []):
                for kind in ("sum", "gauge", "histogram"):
                    for p in m.get(kind, {}).get("dataPoints", []):
                        metrics.append((m["name"], resource, attrs(p.get("attributes")), p))
logs = []
for doc in lines("logs"):
    for rl in doc.get("resourceLogs", []):
        resource = attrs(rl.get("resource", {}).get("attributes"))
        for sl in rl.get("scopeLogs", []):
            for r in sl.get("logRecords", []):
                body = r.get("body", {}).get("stringValue", "")
                logs.append((resource, attrs(r.get("attributes")), body))

if mode == "leaks":
    texts = {}
    for name in ("traces", "metrics", "logs"):
        path = os.path.join(directory, name + ".json")
        texts[name] = open(path).read() if os.path.exists(path) else ""
    needles = []
    for line in sys.stdin:
        what, _, value = line.rstrip("\n").partition("\t")
        if value:
            needles.append((what, value))
    found = []
    for what, value in needles:
        for name, text in texts.items():
            # The words Authorization and Bearer may be in a log (a message
            # about the API's refusals); the values may not. Never print a
            # value: what it is, and where.
            if what.startswith("word:") and name == "logs":
                continue
            n = text.lower().count(value.lower()) if what.startswith("word:") else text.count(value)
            if n:
                found.append("%s: %d times in %s" % (what, n, name))
    kinds = sorted(set(w.split(":")[0] if w.startswith("word:") else w.rsplit(" ", 1)[-1] if w.endswith(".key") else w for w, v in needles))
    print("leak check: %d values (%s) in %d spans, %d metric points, %d log records" % (
        len(needles), "; ".join(kinds), len(spans), len(metrics), len(logs)))
    if found:
        print("LEAKS:\n  " + "\n  ".join(found))
        sys.exit(1)
    # Nothing to search would pass: each signal must have arrived.
    empty = [n for n, c in (("spans", spans), ("metric points", metrics), ("log records", logs)) if not c]
    if empty:
        print("NOTHING TO CHECK: no " + ", no ".join(empty))
        sys.exit(1)
    sys.exit(0)

problems, facts = [], []


def done():
    if verbose:
        print("\n".join(facts))
    if problems:
        if verbose:
            print("MISSING:\n  " + "\n  ".join(problems))
        sys.exit(1)
    sys.exit(0)


if mode == "operator":
    operator = [s for s in spans if s["_resource"].get("service.name") == "osstreams-consistent-region-operator"
                and s["_resource"].get("streams.job.name") == job]
    checkpoints = [s for s in operator if s["name"] == "streams.consistent_region.checkpoint"
                   and s.get("status", {}).get("code") != 2]
    if not checkpoints:
        problems.append("no checkpoint span of job %s's consistent region operator (%d spans of it)" % (job, len(operator)))
    else:
        resource = checkpoints[0]["_resource"]
        for key in ("k8s.namespace.name", "k8s.pod.name", "k8s.pod.uid", "k8s.node.name",
                    "k8s.deployment.name", "streams.job.uid", "deployment.environment.name"):
            if not resource.get(key) or "$(" in str(resource.get(key)):
                problems.append("the operator's resource has no %s: %s" % (key, resource))
        ids = set(c["spanId"] for c in checkpoints)
        transitions = [s for s in operator if s["name"] == "streams.consistent_region.transition"
                       and s.get("parentSpanId") in ids]
        if not transitions:
            problems.append("no transition span of a checkpoint")
        regions = sorted(set(c["_attrs"].get("streams.consistent_region.index") for c in checkpoints))
        moves = sorted(set("%s>%s" % (t["_attrs"].get("streams.consistent_region.state.from"),
                                      t["_attrs"].get("streams.consistent_region.state.to")) for t in transitions))
        facts.append("operator: %d spans, %d checkpoints of regions %s, %d transitions in them (%s), resource %s" % (
            len(operator), len(checkpoints), regions, len(transitions), ", ".join(moves),
            {k: resource.get(k) for k in ("service.name", "k8s.pod.name", "streams.job.name", "streams.job.uid")}))
        # The PEs' completions: children of their checkpoint, never roots.
        completion = lambda s: s.get("kind") == 2 and s["_attrs"].get("http.route", "").endswith(
            ("/pe/{peId}/checkpoint", "/pe/{peId}/blockingcheckpoint", "/pe/{peId}/reset"))
        completions = [s for s in operator if completion(s) and s.get("parentSpanId") in ids]
        roots = [s for s in operator if completion(s) and not s.get("parentSpanId")]
        if not completions:
            problems.append("no PE's checkpoint completion (a SERVER span) is a child of a checkpoint")
        if roots:
            problems.append("%d PE completions are root spans" % len(roots))
        facts.append("PE completions children of the checkpoints: %d (%s)" % (
            len(completions), ", ".join(sorted(set(s["name"] for s in completions)))))
    names = set(n for n, r, a, p in metrics if r.get("service.name") == "osstreams-consistent-region-operator")
    if "streams.consistent_region.transitions" not in names:
        problems.append("the operator's metrics miss streams.consistent_region.transitions (has %s)" % sorted(names))
    done()

controller = lambda s: s["_resource"].get("service.name") == "osstreams-controller"
submits = [s for s in spans if s["name"] == "streams.job.submit" and s["_attrs"].get("streams.job.name") == job]
submit = next((s for s in submits if s["_attrs"].get("streams.job.submission.outcome") == "submitted"), None)
if submit is None:
    problems.append("no span streams.job.submit of job %s ended submitted (%d of the job)" % (job, len(submits)))
else:
    if submit["_attrs"].get("streams.job.id") != job_id:
        problems.append("the submission's streams.job.id is %r, the job's ID %s" % (submit["_attrs"].get("streams.job.id"), job_id))
    if not controller(submit):
        problems.append("the submission's service.name is %r" % submit["_resource"].get("service.name"))
    for key in ("k8s.namespace.name", "k8s.pod.name", "k8s.pod.uid", "k8s.node.name", "service.version", "deployment.environment.name"):
        if not submit["_resource"].get(key) or "$(" in str(submit["_resource"].get(key)):
            problems.append("the controller's resource has no %s: %s" % (key, submit["_resource"]))
    duration = (int(submit["endTimeUnixNano"]) - int(submit["startTimeUnixNano"])) / 1e9
    steps = [e["name"] for e in submit.get("events", [])]
    facts.append("submission: job %s ID %s, trace %s, %.1f s, %d steps (%s), resource %s" % (
        job, job_id, submit["traceId"], duration, len(steps), ", ".join(steps[-3:]),
        {k: submit["_resource"].get(k) for k in ("service.name", "k8s.pod.name", "k8s.namespace.name", "deployment.environment.name")}))
    launches = [s for s in spans if s["name"] == "streams.pe.launch" and s.get("parentSpanId") == submit["spanId"]]
    if len(launches) < 2:
        problems.append("%d launches of PEs children of the submission, 2 expected" % len(launches))
    ids = {s["spanId"]: s for s in launches}
    creates = [s for s in spans if s["name"] == "create pods" and s.get("parentSpanId") in ids]
    if len(creates) < len(launches) or not launches:
        problems.append("%d pod creations (CLIENT create pods) children of the %d launches" % (len(creates), len(launches)))
    k8s = [s for s in spans if s.get("kind") == 3 and s["traceId"] == submit["traceId"]]
    joined = [s for s in spans if s.get("kind") == 2 and s.get("parentSpanId") in ids
              and s["traceId"] == submit["traceId"] and "/pe/{peId}" in s["_attrs"].get("http.route", "")]
    if not joined:
        problems.append("no request of a PE to the REST API joined its launch's trace")
    facts.append("launches: %d (PEs %s), pod creations: %d, Kubernetes API calls in the trace: %d (%s)" % (
        len(launches), sorted(s["_attrs"].get("streams.pe.id") for s in launches), len(creates), len(k8s),
        ", ".join(sorted(set(s["name"] for s in k8s)))))
    facts.append("PE requests joined to their launch: %d (%s)" % (
        len(joined), ", ".join(sorted(set(s["name"] for s in joined)))))
wanted = ("http.server.request.duration", "http.client.request.duration",
          "streams.job.submission.duration", "streams.pe.launches")
names = set(n for n, r, a, p in metrics if r.get("service.name") == "osstreams-controller")
missing = [n for n in wanted if n not in names]
if missing:
    problems.append("the controller's metrics miss %s (has %s)" % (missing, sorted(names)))
processed = [p for n, r, a, p in metrics if n.startswith("pe_input_n_tuples_processed") and a.get("streams_job") == job]
value = max([float(p.get("asDouble", p.get("asInt", 0))) for p in processed] or [0])
if value <= 0:
    problems.append("no scraped pe_input_n_tuples_processed of job %s above 0 (%d points)" % (job, len(processed)))
facts.append("controller metrics: %s; PE metric pe_input_n_tuples_processed: %d points, up to %d" % (
    ", ".join(sorted(names)), len(processed), value))
sink = [l for l in logs if "E2E received" in l[2]]
controller_logs = [l for l in logs if l[0].get("k8s.container.name") == "controller"]
if not sink or not controller_logs:
    problems.append("logs: %d records of the sink, %d of the controller" % (len(sink), len(controller_logs)))
facts.append("logs: %d records, %d of the sink, %d of the controller" % (len(logs), len(sink), len(controller_logs)))
facts.append("received: %d spans, %d metric points, %d log records" % (len(spans), len(metrics), len(logs)))
done()
PY
}

job_id() {
  kn get streamsjob "$JOB" -o jsonpath='{.spec.id}'
}

telemetry_arrived() {
  fetch_exported || return 1
  python3 "$CHECK" "$EXPORTED" "$JOB" "$(job_id)" ready
}

# The token of job $1, base64-encoded as in its secret (the secret its
# annotation names): empty without one.
job_token_base64() {
  local secret
  secret=$(job_token_secret "$1")
  [ -n "$secret" ] || return 0
  kn get secret "$secret" -o jsonpath='{.data.token}'
}

# The values that must not leave the installation: "<what>\t<value>" lines.
secret_values() {
  local encoded secret key
  encoded=$(repository_password_base64)
  printf 'the repository password\t%s\n' "$(base64 -d <<< "$encoded")"
  encoded=$(api_token_base64)
  printf "the instance's API token\t%s\n" "$(base64 -d <<< "$encoded")"
  # The token of each job by name: the first job's, kept before run_job
  # deleted it (check_running_job), and the consistent region job's, which
  # runs; then any other token secret of the namespace, once each.
  local job seen=""
  for job in "$JOB" "$CR_JOB"; do
    encoded=$(cat "$SECRETS_DIR/token-$job" 2> /dev/null || true)
    [ -n "$encoded" ] || encoded=$(job_token_base64 "$job")
    [ -n "$encoded" ] || continue
    printf "job %s's API token\t%s\n" "$job" "$(base64 -d <<< "$encoded")"
    seen="$seen $encoded"
  done
  while IFS= read -r encoded; do
    [ -n "$encoded" ] || continue
    case " $seen " in *" $encoded "*) continue ;; esac
    printf "a job's API token\t%s\n" "$(base64 -d <<< "$encoded")"
    seen="$seen $encoded"
  done < <(job_tokens_base64 | sort -u)
  printf "the collector's bearer token\t%s\n" "$BEARER_TOKEN"
  printf 'word:Bearer\tBearer\n'
  printf 'word:authorization\tauthorization\n'
  printf 'the restricted property\t%s\n' "$RESTRICTED_VALUE"
  printf 'the submission-time value\t%s\n' "$SUBMISSION_VALUE"
  printf 'a private key\tPRIVATE KEY-----\n'
  # Every key of the namespace's secrets: a line of its PEM text.
  for secret in $(kn get secrets -o name); do
    for key in tls.key ca.key previous.key; do
      encoded=$(kn get "$secret" -o go-template="{{index .data \"$key\"}}" 2> /dev/null || true)
      [ -n "$encoded" ] && [ "$encoded" != "<no value>" ] || continue
      base64 -d <<< "$encoded" | grep -v -- '-----' | sed -n '1,2p' \
        | while IFS= read -r line; do printf '%s %s\t%s\n' "${secret#secret/}" "$key" "$line"; done
    done
  done
}

check_telemetry() {
  log "Checking what the OpenTelemetry Collector received"
  # Until everything arrived, or the timeout: the report then says what did
  # not.
  local end=$((SECONDS + TIMEOUT))
  until telemetry_arrived > /dev/null 2>&1 || [ "$SECONDS" -ge "$end" ]; do
    sleep 5
  done
  fetch_exported || fail "cannot read what the collector exported"
  python3 "$CHECK" "$EXPORTED" "$JOB" "$(job_id)" report | tee -a "$SUMMARY" \
    || fail "the collector did not receive the job's telemetry (see $SUMMARY)"

}

# Nothing the collector received holds a secret, a key or a value of the job;
# the collector's token is in its secret only.
check_leaks() {
  log "Checking that nothing exported holds a secret, a key or a value of the job"
  fetch_exported || fail "cannot read what the collector exported"
  secret_values > "$SECRETS_DIR/needles"
  [ "$(grep -c "private key\|tls.key\|ca.key" "$SECRETS_DIR/needles")" -ge 3 ] \
    || fail "no private key found in the namespace's secrets"
  local job
  for job in "$JOB" "$CR_JOB"; do
    grep -q "^job $job's API token" "$SECRETS_DIR/needles" \
      || fail "the API token of job $job is not among the values searched"
  done
  [ "$(grep "API token" "$SECRETS_DIR/needles" | cut -f2 | sort | uniq -d | wc -l)" -eq 0 ] \
    || fail "two jobs have the same API token"
  python3 "$CHECK" "$EXPORTED" "$JOB" "$(job_id)" leaks < "$SECRETS_DIR/needles" | tee -a "$SUMMARY" \
    || fail "what the installation exports holds a secret (see $SUMMARY)"
  # The bearer token: only in its secret; the pods refer to the secret.
  local found
  found=$({
    kn get deployments,replicasets,pods,services,configmaps,events,streamsjobs,streamspes,streamscros -o yaml
    for pod in $(kn get pods -o name); do
      for c in $(container_names "$pod"); do
        kn logs "$pod" -c "$c" --tail=-1 2>&1 || true
      done
    done
  } | grep -cF -e "$BEARER_TOKEN" -e "$(printf '%s' "$BEARER_TOKEN" | base64)" || true)
  [ "$found" -eq 0 ] || fail "the collector's bearer token is in $found lines of resources or logs"
  [ "$(kn get deployment "$RELEASE" \
    -o jsonpath='{.spec.template.spec.containers[?(@.name=="controller")].env[?(@.name=="OTEL_EXPORTER_OTLP_HEADERS")].valueFrom.secretKeyRef.name}')" = otel-auth ] \
    || fail "the controller does not get OTEL_EXPORTER_OTLP_HEADERS from secret otel-auth"
  report "the collector's bearer token is in no resource but its secret, and in no log; the controller gets the headers from secret otel-auth"
}

# The bundle of tests/e2e/consistent, as consistent.sh compiles it.
build_cr_sab() {
  if [ -n "$CR_SAB" ]; then
    [ -f "$CR_SAB" ] || fail "CR_SAB=$CR_SAB does not exist"
    return
  fi
  local sab=$SAB app_dir=$APP_DIR main=$MAIN_COMPOSITE app_out=$APP_OUT name=$SAB_NAME
  SAB='' APP_DIR=$ROOT/tests/e2e/consistent MAIN_COMPOSITE=e2e.consistent::Main
  APP_OUT=$ROOT/build/e2e/consistent-app SAB_NAME=$CR_SAB_NAME
  build_sab
  CR_SAB=$SAB
  SAB=$sab APP_DIR=$app_dir MAIN_COMPOSITE=$main APP_OUT=$app_out SAB_NAME=$name
}

# The job with consistent regions: its bundle, its claim, the job.
start_cr_job() {
  local sab=$SAB name=$SAB_NAME
  SAB=$CR_SAB SAB_NAME=$CR_SAB_NAME
  upload_bundle
  SAB=$sab SAB_NAME=$name
  log "Submitting job $CR_JOB (consistent regions), its checkpoints on the claim $CR_PVC"
  kn apply -f - << YAML
apiVersion: v1
kind: PersistentVolumeClaim
metadata:
  name: $CR_PVC
spec:
  accessModes: ["ReadWriteOnce"]
  resources:
    requests:
      storage: 1Gi
YAML
  kn apply -f "$CR_MANIFEST"
}

cro_available() {
  [ "$(kn get deployment "$CRO" -o jsonpath='{.status.availableReplicas}')" = 1 ]
}

cr_telemetry_arrived() {
  fetch_exported || return 1
  python3 "$CHECK" "$EXPORTED" "$CR_JOB" "" operator
}

# The consistent region operator's telemetry: the controller's settings, its
# spans.
check_operator_telemetry() {
  log "Checking the telemetry of the consistent region operator $CRO"
  wait_for "the consistent region operator $CRO to be available" "$TIMEOUT" cro_available
  local headers ca
  headers=$(kn get deployment "$CRO" \
    -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="OTEL_EXPORTER_OTLP_HEADERS")].valueFrom.secretKeyRef.name}')
  [ "$headers" = otel-auth ] || fail "the operator does not get OTEL_EXPORTER_OTLP_HEADERS from secret otel-auth: '$headers'"
  ca=$(kn get deployment "$CRO" -o jsonpath='{.spec.template.spec.volumes[?(@.name=="telemetry-ca")].configMap.name}')
  [ "$ca" = otel-ca ] || fail "the operator does not mount the collector's CA (config map otel-ca): '$ca'"
  local end=$((SECONDS + TIMEOUT))
  until cr_telemetry_arrived > /dev/null 2>&1 || [ "$SECONDS" -ge "$end" ]; do
    sleep 5
  done
  fetch_exported || fail "cannot read what the collector exported"
  python3 "$CHECK" "$EXPORTED" "$CR_JOB" "" operator report | tee -a "$SUMMARY" \
    || fail "the collector did not receive the consistent region operator's telemetry (see $SUMMARY)"
  report "the operator $CRO gets the headers from secret otel-auth and mounts the collector's CA (config map otel-ca)"
}

stop_cr_job() {
  log "Deleting job $CR_JOB"
  kn delete streamsjob "$CR_JOB" --wait=true --timeout "${TIMEOUT}s"
  kn delete pvc "$CR_PVC" --wait=false
}

check_running_job() {
  check_telemetry
  # The job's API token, for check_leaks: run_job deletes the job, and its
  # token's secret with it.
  job_token_base64 "$JOB" > "$SECRETS_DIR/token-$JOB"
  [ -s "$SECRETS_DIR/token-$JOB" ] || fail "job $JOB has no API token"
}

otel_diagnostics() {
  local dir=$ARTIFACTS/diagnostics
  mkdir -p "$dir"
  k version > /dev/null 2>&1 || return 0
  ko get all -o wide > "$dir/otel.txt" 2>&1 || true
  ko logs "deployment/$COLLECTOR" -c collector --tail=-1 > "$dir/logs-otel-collector.txt" 2>&1 || true
  fetch_exported || true
  echo "--- collector (last 30 lines)"
  tail -n 30 "$dir/logs-otel-collector.txt" 2> /dev/null || true
  echo "--- exported"
  ls -la "$EXPORTED" 2> /dev/null || true
}

otel_cleanup() {
  local rc=$?
  set +e
  rm -rf "$SECRETS_DIR"
  if [ "$rc" -ne 0 ]; then
    otel_diagnostics
  fi
  (exit "$rc")
  cleanup
}

main() {
  mkdir -p "$ARTIFACTS"
  rm -f "$SUMMARY"
  trap otel_cleanup EXIT
  for tool in docker "$KIND" "$KUBECTL" "$HELM" "$OPENSSL" python3; do
    command -v "$tool" > /dev/null || fail "$tool not found"
  done
  docker image inspect "$RUNTIME_IMAGE" > /dev/null 2>&1 \
    || fail "image $RUNTIME_IMAGE not found; run make runtime-image-build"
  [ -n "$SUBMISSION_VALUE" ] || fail "no otelMarker in $JOB_MANIFEST"
  write_check
  build_sab
  build_cr_sab
  create_cluster
  if [ "$PRELOAD_IMAGES" = 1 ]; then
    preload_images
  fi
  install_collector
  install_chart
  upload_bundle
  run_job
  # After the first job: kind.sh's run_job wants no PE left once it deleted
  # its job.
  start_cr_job
  check_operator_telemetry
  check_leaks
  stop_cr_job
  check_controller_log
  log "Summary"
  cat "$SUMMARY"
  if [ "$KEEP" != 1 ]; then
    log "Uninstalling the chart"
    "$HELM" --kube-context "kind-$CLUSTER" uninstall "$RELEASE" --namespace "$NAMESPACE" --wait
  fi
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
