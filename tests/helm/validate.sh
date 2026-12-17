#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Lints the osstreams Helm chart and validates what it renders, with several
# value sets, against the Kubernetes JSON schemas of the oldest supported and
# a current Kubernetes version (kubeconform, strict). Custom resources are
# checked against schemas generated from the chart's CRDs, the
# ServiceMonitor against the Prometheus Operator's and the Certificate
# against cert-manager's. Then checks where the secrets go: the repository's
# password, the API's token, and the TLS keys (the servers' in their
# secrets and the containers that serve TLS only, the CA's in its own
# secret, which no pod mounts), the names of the certificates the chart
# generates, and the consistent region operators' service account and role.
#
# Usage: tests/helm/validate.sh
#
# Needs helm, kubeconform, openssl and python3 with PyYAML on PATH (or HELM,
# KUBECONFORM, OPENSSL, PYTHON). The schemas are downloaded from GitHub
# (raw.githubusercontent.com) and cached in $CACHE_DIR.
#
#   K8S_VERSIONS  Kubernetes versions to validate against (default: "1.29.0 1.37.0")
#   CACHE_DIR     schema cache (default: build/helm-validate/cache)
#

set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
CHART=$ROOT/deploy/helm/osstreams
HELM=${HELM:-helm}
KUBECONFORM=${KUBECONFORM:-kubeconform}
OPENSSL=${OPENSSL:-openssl}
PYTHON=${PYTHON:-python3}
K8S_VERSIONS=${K8S_VERSIONS:-1.29.0 1.37.0}
OUT=${OUT:-$ROOT/build/helm-validate}
CACHE_DIR=${CACHE_DIR:-$OUT/cache}

rm -rf "$OUT/rendered" "$OUT/schemas"
mkdir -p "$OUT/rendered" "$OUT/schemas" "$CACHE_DIR"

# Value sets: the defaults, every optional part turned on, existing secrets
# and service accounts, an existing TLS secret shared with the consistent
# region operators, TLS from cert-manager, TLS turned off, job tokens
# turned off, data-plane TLS turned on, and telemetry turned on (with every
# option, and metrics only).
declare -A VALUE_SETS=(
  [default]=""
  [all]="--set metrics.serviceMonitor.enabled=true
         --set metrics.grafanaDashboards.enabled=true
         --set networkPolicy.enabled=true
         --set repository.persistence.enabled=true
         --set repository.persistence.storageClassName=standard
         --set controller.checkpointHostPath=/var/lib/streams/checkpoint
         --set controller.dataHostPath=/var/lib/streams/data
         --set controller.insecureRegistries[0]=kind-registry:5000
         --set controller.insecureRegistries[1]=localhost:5001
         --set controller.registryCA.configMap=registry-ca
         --set controller.registryProxy.httpsProxy=http://proxy.example.com:3128
         --set controller.registryProxy.noProxy=.cluster.local
         --set processingElements.pullBundles=false
         --set processingElements.allocator=glibc
         --set imagePullSecrets[0]=registry
         --set processingElements.image.tag=7.x86_64.debug"
  [external]="--set serviceAccount.create=false
              --set serviceAccount.name=streams
              --set rbac.create=false
              --set repository.persistence.enabled=true
              --set repository.persistence.existingClaim=bundles
              --set repository.auth.existingSecret=bundles-auth
              --set api.auth.existingSecret=api-auth
              --set tls.existingSecret=streams-tls
              --set tls.operators.existingSecret=streams-tls-operators
              --set consistentRegionOperators.serviceAccount.create=false
              --set consistentRegionOperators.serviceAccount.name=streams-operators"
  [sharedtls]="--set tls.existingSecret=streams-tls"
  [certmanager]="--set tls.certManager.issuerRef.name=streams-ca
                 --set tls.certManager.issuerRef.kind=ClusterIssuer
                 --set tls.clusterDomain=k8s.example.com"
  [notls]="--set tls.enabled=false"
  [nojobtokens]="--set api.auth.jobTokens=false"
  [dataplane]="--set tls.dataPlane.enabled=true
               --set tls.dataPlane.certDuration=48h
               --set tls.dataPlane.renewBefore=16h"
  [telemetry]="--set telemetry.enabled=true
                --set telemetry.otlp.endpoint=https://otel-collector.observability.svc:4318
                --set telemetry.otlp.headers.secret=otel-auth
                --set telemetry.otlp.ca.configMap=otel-ca
                --set telemetry.otlp.clientCertificate.secret=otel-client
                --set telemetry.otlp.compression=gzip
                --set telemetry.traces.sampler=parentbased_traceidratio
                --set telemetry.traces.samplerArg=0.25
                --set telemetry.traces.kubernetesApiSpans=all
                --set telemetry.metrics.exportInterval=15s
                --set telemetry.resourceAttributes.deployment\\.environment\\.name=test
                --set telemetry.extraEnv[0].name=OTEL_BSP_SCHEDULE_DELAY
                --set-string telemetry.extraEnv[0].value=2000"
  [telemetrymetrics]="--set telemetry.enabled=true
                       --set telemetry.otlp.endpoint=http://otel-collector.observability:4318
                       --set telemetry.otlp.ca.secret=otel-ca
                       --set telemetry.traces.enabled=false"
  [dataplanepolicy]="--set tls.dataPlane.enabled=true
                     --set tls.dataPlane.certDuration=48h
                     --set tls.dataPlane.renewBefore=16h
                     --set tls.dataPlane.crlDuration=24h
                     --set tls.dataPlane.caRotation=2026-12-16
                     --set tls.dataPlane.admissionPolicy.enabled=true"
)

# Whether Kubernetes $1 serves ValidatingAdmissionPolicy (v1 from 1.30).
serves_policies() {
  [ "$(printf '%s\n' 1.30.0 "$1" | sort -V | sed -n 1p)" = 1.30.0 ]
}

echo "== helm lint"
for set in "${!VALUE_SETS[@]}"; do
  # shellcheck disable=SC2086
  "$HELM" lint --strict "$CHART" ${VALUE_SETS[$set]}
done

# The published Kubernetes JSON schemas have no CustomResourceDefinition (the
# API server's apiextensions part serves it): check the CRDs here, and
# generate the schemas of their custom resources. The end-to-end test
# (tests/e2e/kind.sh) installs them on a real API server.
echo "== CRDs, and schemas of the chart's custom resources"
"$PYTHON" - "$CHART/crds" "$OUT/schemas" <<'PY'
import json, os, sys, yaml

crds, out = sys.argv[1], sys.argv[2]
for name in sorted(os.listdir(crds)):
    with open(os.path.join(crds, name)) as f:
        crd = yaml.safe_load(f)
    where = "%s: " % name
    assert crd["apiVersion"] == "apiextensions.k8s.io/v1", where + crd["apiVersion"]
    assert crd["kind"] == "CustomResourceDefinition", where + crd["kind"]
    spec = crd["spec"]
    names = spec["names"]
    assert crd["metadata"]["name"] == "%s.%s" % (names["plural"], spec["group"]), where + "name"
    assert spec["scope"] in ("Namespaced", "Cluster"), where + "scope"
    assert sum(1 for v in spec["versions"] if v.get("storage")) == 1, where + "storage versions"
    for version in spec["versions"]:
        assert version["schema"]["openAPIV3Schema"]["type"] == "object", where + "schema"
    for version in spec["versions"]:
        schema = dict(version["schema"]["openAPIV3Schema"])
        props = dict(schema.get("properties", {}))
        props.setdefault("apiVersion", {"type": "string"})
        props.setdefault("kind", {"type": "string"})
        props.setdefault("metadata", {"type": "object"})
        schema["properties"] = props
        path = os.path.join(out, spec["group"])
        os.makedirs(path, exist_ok=True)
        fn = "%s_%s.json" % (spec["names"]["kind"].lower(), version["name"])
        with open(os.path.join(path, fn), "w") as f:
            json.dump(schema, f, indent=2)
        print("  %s/%s" % (spec["group"], fn))
PY

LOCATIONS=(
  -skip CustomResourceDefinition
  -schema-location default
  -schema-location "$OUT/schemas/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json"
  -schema-location "https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json"
)

for version in $K8S_VERSIONS; do
  echo "== Kubernetes $version"
  for set in "${!VALUE_SETS[@]}"; do
    file=$OUT/rendered/$set-$version.yaml
    # The admission policy: the chart fails where Kubernetes does not serve it.
    if [ "$set" = dataplanepolicy ] && ! serves_policies "$version"; then
      # shellcheck disable=SC2086
      if out=$("$HELM" template osstreams "$CHART" --namespace streams \
          --kube-version "$version" ${VALUE_SETS[$set]} 2>&1); then
        echo "the chart renders tls.dataPlane.admissionPolicy for Kubernetes $version" >&2
        exit 1
      fi
      grep -q "ValidatingAdmissionPolicy" <<<"$out" || { echo "$out" >&2; exit 1; }
      echo "-- $set: refused (Kubernetes $version serves no ValidatingAdmissionPolicy)"
      continue
    fi
    # shellcheck disable=SC2086
    "$HELM" template osstreams "$CHART" --namespace streams --include-crds \
      --kube-version "$version" ${VALUE_SETS[$set]} > "$file"
    echo "-- $set: $(grep -c '^kind:' "$file") objects"
    "$KUBECONFORM" -strict -summary -cache "$CACHE_DIR" \
      -kubernetes-version "$version" "${LOCATIONS[@]}" "$file"
  done
  echo "-- examples"
  "$KUBECONFORM" -strict -summary -cache "$CACHE_DIR" \
    -kubernetes-version "$version" "${LOCATIONS[@]}" \
    "$ROOT/deploy/examples" "$ROOT/tests/e2e/manifests"
done

# The bundle repository's password and the REST API's token: each in the
# Secret the chart generates (or the existing one), referred to by the
# containers that need it, and nowhere else in clear or in base64 (pod
# arguments, environment values...).
echo "== the bundle repository's password and the REST API's token"
"$PYTHON" - "$OUT"/rendered/*.yaml <<'PY'
import base64, sys, yaml

for path in sys.argv[1:]:
    docs = [d for d in yaml.safe_load_all(open(path)) if d]
    secrets = {d["metadata"]["name"]: d for d in docs if d["kind"] == "Secret"}
    deployment = next(d for d in docs if d["kind"] == "Deployment")
    containers = {c["name"]: c for c in deployment["spec"]["template"]["spec"]["containers"]}
    # The service account's token: the controller's container alone mounts it.
    podspec = deployment["spec"]["template"]["spec"]
    assert podspec["automountServiceAccountToken"] is False, path
    [token] = [v for v in podspec["volumes"] if v["name"] == "serviceaccount-token"]
    assert [s for s in token["projected"]["sources"] if "serviceAccountToken" in s], path
    for cname, c in containers.items():
        mounts = [m["name"] for m in c.get("volumeMounts", [])]
        assert ("serviceaccount-token" in mounts) == (cname == "controller"), path + ": " + cname
    text = open(path).read()
    names = {}
    for what, generated, existing, key in (
        ("password", "osstreams-repository", "bundles-auth", "password"),
        ("token", "osstreams-api", "api-auth", "token"),
    ):
        if "external" in path:
            assert not secrets, path + ": a Secret with existing secrets"
            names[what] = existing
            continue
        assert generated in secrets, path + ": no Secret for the " + what
        assert secrets[generated]["type"] == "Opaque", path + ": type of " + generated
        data = secrets[generated]["data"]
        assert list(data) == [key], path + ": keys of " + generated
        encoded = data[key]
        value = base64.b64decode(encoded).decode()
        assert len(value) == 32 and value.isalnum(), path + ": " + what
        assert value not in text and text.count(encoded) == 1, path + ": the " + what + " leaks"
        names[what] = generated
    if "external" not in path:
        assert {"osstreams-repository", "osstreams-api"} <= set(secrets), path
    password, token = names["password"], names["token"]
    for c, var, name, key in (
        ("controller", "STREAMS_REPOSITORY_PASSWORD", password, "password"),
        ("repository", "REDISCLI_AUTH", password, "password"),
        ("controller", "STREAMS_API_TOKEN", token, "token"),
    ):
        env = {e["name"]: e for e in containers[c]["env"]}
        assert env[var]["valueFrom"]["secretKeyRef"] == {"name": name, "key": key}, path + ": " + var
    env = {e["name"]: e for e in containers["controller"]["env"]}
    assert env["STREAMS_REPOSITORY_SECRET"]["value"] == password, path
    assert env["STREAMS_API_SECRET"]["value"] == token, path
    # The repository's container has no business with the token.
    assert all(
        e.get("valueFrom", {}).get("secretKeyRef", {}).get("name") != token
        for e in containers["repository"]["env"]
    ), path + ": the repository container has the token"
    # Job tokens: on unless turned off. The controller creates the secret of
    # each job's token (only with job tokens), and reads it back: get, and
    # create with job tokens, on secrets; no list, watch, update or delete.
    jobs = "false" if "nojobtokens" in path else "true"
    assert env["STREAMS_API_JOB_TOKENS"]["value"] == jobs, path + ": STREAMS_API_JOB_TOKENS"
    roles = {d["metadata"]["name"]: d for d in docs if d["kind"] == "Role"}
    if "osstreams" in roles:
        verbs = [
            sorted(rule["verbs"])
            for rule in roles["osstreams"]["rules"]
            if "secrets" in rule["resources"]
        ]
        dataplane = "dataplane" in path
        if dataplane:
            wanted = [["create", "get", "update", "watch"]]
        else:
            wanted = [["get"]] if jobs == "false" else [["create", "get"]]
        assert verbs == wanted, path + ": secrets " + str(verbs)
    # Data-plane TLS: off unless turned on; the CA's secret is the
    # controller's (the chart renders none), and no job may name it.
    dataplane = "true" if "dataplane" in path else "false"
    assert env["STREAMS_DATA_TLS"]["value"] == dataplane, path + ": STREAMS_DATA_TLS"
    assert env["STREAMS_DATA_TLS_CA_SECRET"]["value"] == "osstreams-data-plane-ca", path
    assert env["STREAMS_DATA_TLS_CRL_CONFIG_MAP"]["value"] == "osstreams-data-plane-crl", path
    assert "osstreams-data-plane-ca" not in secrets, path + ": the chart renders the data-plane CA"
    assert not any(
        d["kind"] == "ConfigMap" and d["metadata"]["name"] == "osstreams-data-plane-crl" for d in docs
    ), path + ": the chart renders the CRLs' config map (the controller's)"
    policy = "dataplanepolicy" in path
    if dataplane == "true":
        assert env["STREAMS_DATA_TLS_CERT_DURATION"]["value"] == "48h", path
        assert env["STREAMS_DATA_TLS_RENEW_BEFORE"]["value"] == "16h", path
        crl = "24h" if policy else "168h"
        assert env["STREAMS_DATA_TLS_CRL_DURATION"]["value"] == crl, path
        if policy:
            assert env["STREAMS_DATA_TLS_CA_ROTATION"]["value"] == "2026-12-16", path
        else:
            assert "STREAMS_DATA_TLS_CA_ROTATION" not in env, path
    else:
        assert "STREAMS_DATA_TLS_CERT_DURATION" not in env, path
        assert "STREAMS_DATA_TLS_CRL_DURATION" not in env, path
    # The admission policy of the data plane's secrets: only where asked for;
    # the controller's service account alone writes them (the garbage
    # collector and the namespace controller delete them), in the release's
    # namespace.
    policies = [d for d in docs if d["kind"] == "ValidatingAdmissionPolicy"]
    bindings = [d for d in docs if d["kind"] == "ValidatingAdmissionPolicyBinding"]
    if policy:
        [vap] = policies
        [binding] = bindings
        name = "streams-osstreams-data-plane-secrets"
        assert vap["metadata"]["name"] == name and binding["metadata"]["name"] == name, path
        assert vap["spec"]["failurePolicy"] == "Fail", path
        [rule] = vap["spec"]["matchConstraints"]["resourceRules"]
        assert sorted(rule["operations"]) == ["CREATE", "DELETE", "UPDATE"], path
        assert sorted(rule["resources"]) == ["configmaps", "secrets"], path
        match = vap["spec"]["matchConditions"][0]["expression"]
        for needle in ("streams.ibm.com/data-tls", "streams.ibm.com/data-tls-ca", "osstreams-data-plane-crl"):
            assert needle in match, path + ": " + needle
        [validation] = vap["spec"]["validations"]
        rule = validation["expression"]
        assert "'system:serviceaccount:streams:osstreams'" in rule, path
        assert "generic-garbage-collector" in rule and "namespace-controller" in rule, path
        # The garbage collector may also take the owner references off, nothing else.
        [owners] = vap["spec"]["variables"]
        assert owners["name"] == "ownersOnly" and "variables.ownersOnly" in rule, path
        for needle in ("object.data == oldObject.data", "object.metadata.labels == oldObject"):
            assert needle in owners["expression"], path + ": " + needle
        assert binding["spec"]["policyName"] == name, path
        assert binding["spec"]["validationActions"] == ["Deny"], path
        assert binding["spec"]["matchResources"]["namespaceSelector"] == {
            "matchLabels": {"kubernetes.io/metadata.name": "streams"}
        }, path
    else:
        assert not policies and not bindings, path + ": an admission policy not asked for"

    print(
        "  %s: secrets %s, %s; job tokens %s; data-plane TLS %s"
        % (path.rsplit("/", 1)[-1], password, token, jobs, dataplane)
    )
PY

# TLS: the secrets of the certificates (the chart's: the controller's and
# the consistent region operators' certificates, keys and CA certificate,
# the CA's certificate and key in another), or cert-manager's Certificates,
# or the user's secrets; which pods mount what; Redis on its TLS port only;
# the names of the certificates. And the operators' service account and role.
echo "== TLS"
"$PYTHON" - "$OPENSSL" "$OUT"/rendered/*.yaml <<'PY'
import base64, subprocess, sys, tempfile, yaml

openssl, paths = sys.argv[1], sys.argv[2:]


def names(domain):
    ns = "streams"
    return [
        "streams-api",
        "streams-api." + ns,
        "streams-api.%s.svc" % ns,
        "streams-api.%s.svc.%s" % (ns, domain),
    ]


def operator_names(domain):
    return ["*.streams.svc", "*.streams.svc." + domain]


def x509(pem, *args):
    with tempfile.NamedTemporaryFile(suffix=".pem") as f:
        f.write(pem)
        f.flush()
        return subprocess.run(
            [openssl, "x509", "-in", f.name, "-noout"] + list(args),
            check=True, capture_output=True, text=True,
        ).stdout


for path in paths:
    name = path.rsplit("/", 1)[-1]
    docs = [d for d in yaml.safe_load_all(open(path)) if d]
    text = open(path).read()
    secrets = {d["metadata"]["name"]: d for d in docs if d["kind"] == "Secret"}
    certificates = [d for d in docs if d["kind"] == "Certificate"]
    pod = next(d for d in docs if d["kind"] == "Deployment")["spec"]["template"]["spec"]
    containers = {c["name"]: c for c in pod["containers"]}
    volumes = {v["name"]: v for v in pod.get("volumes", [])}
    redis = containers["repository"]["args"]
    probe = containers["repository"]["readinessProbe"]["exec"]["command"]
    env = {e["name"]: e.get("value") for e in containers["controller"]["env"]}
    # The operators' service account: the chart's own, or the user's; its
    # role reads the job's resources and writes its consistent regions,
    # never secrets, nor what the controller alone creates.
    operators = "streams-operators" if "external" in name else "osstreams-consistent-region-operator"
    assert env["STREAMS_OPERATOR_SERVICE_ACCOUNT"] == operators, path
    accounts = [d["metadata"]["name"] for d in docs if d["kind"] == "ServiceAccount"]
    assert (operators in accounts) == ("external" not in name), path
    roles = {d["metadata"]["name"]: d for d in docs if d["kind"] == "Role"}
    if "osstreams-consistent-region-operator" in roles:
        rules = roles["osstreams-consistent-region-operator"]["rules"]
        resources = {r for rule in rules for r in rule["resources"]}
        assert not resources & {"secrets", "configmaps", "deployments", "services"}, resources
        [binding] = [
            d for d in docs
            if d["kind"] == "RoleBinding" and d["roleRef"]["name"] == "osstreams-consistent-region-operator"
        ]
        assert binding["subjects"] == [
            {"kind": "ServiceAccount", "name": operators, "namespace": "streams"}
        ], path
    # No job may name the CA's secret (nor the others, which the controller
    # knows from their variables).
    assert "osstreams-tls-ca" in env["STREAMS_PROTECTED_SECRETS"].split(","), path
    if "notls" in name:
        assert not any("tls" in s for s in secrets) and not certificates, path
        assert not any(v.startswith("tls") for v in volumes), path + ": a TLS volume without TLS"
        assert redis[:2] == ["--port", "6379"] and "--tls-port" not in redis, path
        assert "--tls" not in probe, path
        assert not any(k.startswith("STREAMS_TLS_") for k in env), path
        print("  %s: no TLS" % name)
        continue
    existing = "external" in name or "sharedtls" in name
    tls = "streams-tls" if existing else "osstreams-tls"
    ops = "streams-tls-operators" if "external" in name else "streams-tls" if existing else "osstreams-tls-operators"
    if "certmanager" in name:
        tls, ops = tls + "-cm", ops + "-cm"
    # The pod: the controller and the repository mount the server's secret,
    # three keys of it and no other, readable by the pod's group; the
    # controller the CA of the operators' secret, if another.
    volume = volumes["tls"]["secret"]
    assert volume["secretName"] == tls, path
    assert [i["key"] for i in volume["items"]] == ["tls.crt", "tls.key", "ca.crt"], path
    assert volume["defaultMode"] == 0o440, path
    for c in ("controller", "repository"):
        mounts = {m["name"]: m for m in containers[c]["volumeMounts"]}
        assert mounts["tls"]["mountPath"] == "/etc/streams/tls" and mounts["tls"]["readOnly"], c
    assert env["STREAMS_TLS_SECRET"] == tls, path
    assert env["STREAMS_TLS_CA_FILE"] == "/etc/streams/tls/ca.crt", path
    assert env["STREAMS_TLS_OPERATOR_SECRET"] == ops, path
    assert env["STREAMS_TLS_CA_SWITCH_DELAY"] == "300", path
    if ops == tls:
        assert "tls-operators-ca" not in volumes and "STREAMS_TLS_OPERATOR_CA_FILE" not in env, path
    else:
        volume = volumes["tls-operators-ca"]["secret"]
        assert volume["secretName"] == ops, path
        assert volume["items"] == [{"key": "ca.crt", "path": "ca.crt"}], path
        mounts = {m["name"]: m for m in containers["controller"]["volumeMounts"]}
        assert mounts["tls-operators-ca"]["mountPath"] == "/etc/streams/tls-operators", path
        assert env["STREAMS_TLS_OPERATOR_CA_FILE"] == "/etc/streams/tls-operators/ca.crt", path
        mounts = {m["name"] for m in containers["repository"]["volumeMounts"]}
        assert "tls-operators-ca" not in mounts, path
    i = redis.index("--port")
    assert redis[i + 1] == "0", path + ": Redis has a plain port"
    assert redis[redis.index("--tls-port") + 1] == "6379", path
    # Ready whatever the CA of the certificate (a rotation): over loopback.
    assert probe == ["redis-cli", "--tls", "--insecure", "-h", "127.0.0.1", "ping"], path
    # No volume of any pod refers to the CA's secret.
    assert all(
        v.get("secret", {}).get("secretName") != "osstreams-tls-ca" for v in volumes.values()
    ), path
    if existing:
        assert not any("tls" in s for s in secrets) and not certificates, path
        print("  %s: the existing secrets %s, %s" % (name, tls, ops))
        continue
    if "certmanager" in name:
        assert not any("tls" in s for s in secrets), path
        found = {c["spec"]["secretName"]: c["spec"] for c in certificates}
        assert sorted(found) == sorted([tls, ops]), path
        assert found[tls]["dnsNames"] == names("k8s.example.com"), found[tls]["dnsNames"]
        assert found[ops]["dnsNames"] == operator_names("k8s.example.com"), found[ops]["dnsNames"]
        for spec in found.values():
            assert spec["issuerRef"] == {
                "name": "streams-ca", "kind": "ClusterIssuer", "group": "cert-manager.io"
            }, path
            labels = spec["secretTemplate"]["labels"]
            assert labels["app.kubernetes.io/part-of"] == "osstreams", path
        print("  %s: cert-manager Certificates for %s; %s" % (
            name, ", ".join(found[tls]["dnsNames"]), ", ".join(found[ops]["dnsNames"])))
        continue
    # The chart's own CA and certificates.
    assert not certificates, path
    ca = secrets["osstreams-tls-ca"]
    assert ca["type"] == "kubernetes.io/tls", path
    assert list(ca["data"]) == ["tls.crt", "tls.key"], path
    assert int(ca["metadata"]["annotations"]["streams.ibm.com/tls-ca-not-after"]) > 0, path
    assert "CA:TRUE" in x509(base64.b64decode(ca["data"]["tls.crt"]), "-ext", "basicConstraints")
    printed = []
    for secret, expected in ((tls, names("cluster.local")), (ops, operator_names("cluster.local"))):
        server = secrets[secret]
        assert server["type"] == "kubernetes.io/tls", path
        assert list(server["data"]) == ["tls.crt", "tls.key", "ca.crt"], path
        assert server["data"]["ca.crt"] == ca["data"]["tls.crt"], path
        crt = base64.b64decode(server["data"]["tls.crt"])
        sans = x509(crt, "-ext", "subjectAltName").split("\n", 1)[1]
        assert [n.strip()[4:] for n in sans.split(",")] == expected, sans
        with tempfile.NamedTemporaryFile(suffix=".pem") as c, tempfile.NamedTemporaryFile(suffix=".pem") as s:
            c.write(base64.b64decode(ca["data"]["tls.crt"]))
            s.write(crt)
            c.flush()
            s.flush()
            subprocess.run([openssl, "verify", "-CAfile", c.name, s.name], check=True, capture_output=True)
        annotations = server["metadata"]["annotations"]
        assert int(annotations["streams.ibm.com/tls-renew-after"]) > 0, path
        assert len(annotations["streams.ibm.com/tls-names"]) == 16, path
        assert len(annotations["streams.ibm.com/tls-ca"]) == 16, path
        printed.append(sans.strip())
    for key in [ca["data"]["tls.key"]] + [secrets[s]["data"]["tls.key"] for s in (tls, ops)]:
        assert text.count(key) == 1, path + ": a private key leaks"
        assert base64.b64decode(key).decode() not in text, path + ": a private key leaks"
    print("  %s: the chart's CA and certificates for %s; %s" % (name, printed[0], printed[1]))
PY

# Telemetry: off, the controller has no OTEL_* or STREAMS_TELEMETRY* variable
# and no telemetry volume; on, the standard variables, the headers from their
# secret only (never a value, in a pod spec or a config map), the CA and the
# client certificate mounted, the controller's resource.
echo "== telemetry"
"$PYTHON" - "$OUT"/rendered/*.yaml <<'PY'
import sys, yaml

for path in sys.argv[1:]:
    docs = [d for d in yaml.safe_load_all(open(path)) if d]
    deployment = next(d for d in docs if d["kind"] == "Deployment")
    podspec = deployment["spec"]["template"]["spec"]
    containers = {c["name"]: c for c in podspec["containers"]}
    env = {e["name"]: e for e in containers["controller"]["env"]}
    telemetry_vars = sorted(n for n in env if n.startswith(("OTEL_", "STREAMS_TELEMETRY")))
    volumes = sorted(v["name"] for v in podspec["volumes"] if v["name"].startswith("telemetry-"))
    # No pod spec or config map has a literal header value of OTLP.
    for d in docs:
        text = yaml.safe_dump(d)
        if d["kind"] == "ConfigMap":
            assert "OTEL_EXPORTER_OTLP" not in text, path + ": OTLP settings in a config map"
    for c in podspec["containers"]:
        for e in c.get("env", []):
            if e["name"].startswith("OTEL_EXPORTER_OTLP") and e["name"].endswith("HEADERS"):
                assert "value" not in e, path + ": a literal " + e["name"]
    # The repository's container gets no telemetry.
    assert not [e for e in containers["repository"]["env"] if e["name"].startswith("OTEL_")], path
    if "telemetry" not in path:
        assert telemetry_vars == [], path + ": " + str(telemetry_vars)
        assert volumes == [], path + ": " + str(volumes)
        continue
    value = lambda n: env[n]["value"]
    assert value("STREAMS_TELEMETRY") == "true", path
    assert value("OTEL_EXPORTER_OTLP_PROTOCOL") == "http/protobuf", path
    assert value("OTEL_LOGS_EXPORTER") == "none", path
    assert value("OTEL_SERVICE_NAME") == "osstreams-controller", path
    attrs = value("OTEL_RESOURCE_ATTRIBUTES")
    for needle in ("k8s.namespace.name=$(MY_POD_NAMESPACE)", "k8s.pod.name=$(MY_POD_NAME)",
                   "k8s.pod.uid=$(MY_POD_UID)", "k8s.node.name=$(MY_NODE_NAME)",
                   "k8s.container.name=controller", "k8s.deployment.name=osstreams"):
        assert needle in attrs, path + ": " + attrs
    # Every variable the resource refers to comes before it.
    order = [e["name"] for e in containers["controller"]["env"]]
    for ref in ("MY_POD_NAMESPACE", "MY_POD_NAME", "MY_POD_UID", "MY_NODE_NAME"):
        assert order.index(ref) < order.index("OTEL_RESOURCE_ATTRIBUTES"), path + ": " + ref
    assert env["MY_POD_UID"]["valueFrom"]["fieldRef"]["fieldPath"] == "metadata.uid", path
    assert env["MY_NODE_NAME"]["valueFrom"]["fieldRef"]["fieldPath"] == "spec.nodeName", path
    mounts = {m["name"]: m for m in containers["controller"]["volumeMounts"]}
    if "telemetrymetrics" in path:
        assert value("OTEL_TRACES_EXPORTER") == "none", path
        assert value("OTEL_METRICS_EXPORTER") == "otlp", path
        assert value("OTEL_METRIC_EXPORT_INTERVAL") == "60000", path
        assert "OTEL_EXPORTER_OTLP_HEADERS" not in env, path
        assert volumes == ["telemetry-ca"], path
        [ca] = [v for v in podspec["volumes"] if v["name"] == "telemetry-ca"]
        assert ca["secret"]["secretName"] == "otel-ca", path
        assert value("OTEL_EXPORTER_OTLP_CERTIFICATE") == "/etc/streams/telemetry/ca/ca.crt", path
        assert "STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES" not in env, path
        assert attrs.startswith("k8s."), path
        print("  %s: metrics only, %s" % (path.rsplit("/", 1)[1], value("OTEL_EXPORTER_OTLP_ENDPOINT")))
        continue
    assert value("OTEL_EXPORTER_OTLP_ENDPOINT") == "https://otel-collector.observability.svc:4318", path
    assert env["OTEL_EXPORTER_OTLP_HEADERS"]["valueFrom"]["secretKeyRef"] == {
        "name": "otel-auth", "key": "headers"}, path
    assert value("OTEL_EXPORTER_OTLP_COMPRESSION") == "gzip", path
    assert value("OTEL_TRACES_EXPORTER") == "otlp", path
    assert value("OTEL_TRACES_SAMPLER") == "parentbased_traceidratio", path
    assert value("OTEL_TRACES_SAMPLER_ARG") == "0.25", path
    assert value("STREAMS_TELEMETRY_K8S_SPANS") == "all", path
    assert value("OTEL_METRIC_EXPORT_INTERVAL") == "15000", path
    assert value("OTEL_BSP_SCHEDULE_DELAY") == "2000", path
    assert value("STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES") == "deployment.environment.name=test", path
    assert attrs.startswith("$(STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES),"), path
    assert order.index("STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES") < order.index("OTEL_RESOURCE_ATTRIBUTES")
    assert volumes == ["telemetry-ca", "telemetry-client"], path
    assert mounts["telemetry-ca"]["mountPath"] == "/etc/streams/telemetry/ca", path
    assert mounts["telemetry-client"]["mountPath"] == "/etc/streams/telemetry/client", path
    assert value("OTEL_EXPORTER_OTLP_CLIENT_KEY") == "/etc/streams/telemetry/client/tls.key", path
    assert "telemetry-ca" not in [m["name"] for m in containers["repository"]["volumeMounts"]], path
    print("  %s: %s, headers from secret otel-auth, CA and client certificate mounted" % (
        path.rsplit("/", 1)[1], value("OTEL_EXPORTER_OTLP_ENDPOINT")))
PY

# Telemetry settings the chart refuses.
echo "== telemetry settings the chart refuses"
for bad in "" "--set telemetry.otlp.endpoint=grpc://c:4317" \
    "--set telemetry.otlp.protocol=grpc" "--set telemetry.metrics.exportInterval=1h" \
    "--set telemetry.otlp.ca.configMap=a --set telemetry.otlp.ca.secret=b" \
    "--set telemetry.resourceAttributes.team=a\\,b" \
    "--set telemetry.extraEnv[0].name=OTEL_EXPORTER_OTLP_TRACES_HEADERS --set telemetry.extraEnv[0].value=api-key=x" \
    "--set controller.extraEnv[0].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[0].value=api-key=x" \
    "--set telemetry.extraEnv[0].name=OTEL_EXPORTER_OTLP_METRICS_HEADERS --set telemetry.extraEnv[0].valueFrom.configMapKeyRef.name=h --set telemetry.extraEnv[0].valueFrom.configMapKeyRef.key=k" \
    "--set telemetry.otlp.endpoint=https://user:pass@c:4318" \
    "--set telemetry.otlp.endpoint=https://c:4318/?api-key=x" \
    "--set telemetry.extraEnv[0].name=OTEL_EXPORTER_OTLP_TRACES_ENDPOINT --set telemetry.extraEnv[0].value=https://u:p@c:4318/v1/traces" \
    "--set controller.javaOptions=-Dotel.exporter.otlp.headers=api-key=x" \
    "--set controller.extraEnv[0].name=JAVA_TOOL_OPTIONS --set controller.extraEnv[0].value=-Dotel.exporter.otlp.headers=api-key=x" \
    "--set telemetry.extraEnv[0].name=otel_exporter_otlp_headers --set telemetry.extraEnv[0].value=api-key=x" \
    "--set controller.extraEnv[0].name=Otel.Exporter.Otlp.Traces.Headers --set controller.extraEnv[0].value=api-key=x" \
    "--set controller.javaOptions=-DOTEL.EXPORTER.OTLP.HEADERS=api-key=x" \
    "--set controller.javaOptions=-Dotel-exporter-otlp-headers=api-key=x" \
    "--set controller.extraEnv[0].name=JDK_JAVA_OPTIONS --set controller.extraEnv[0].value=-DOtel_Exporter_Otlp_Headers=api-key=x" \
    "--set telemetry.extraEnv[0].name=otel_exporter_otlp_traces_endpoint --set telemetry.extraEnv[0].value=https://u:p@c/v1/traces" \
    "--set controller.extraEnv[0].name=OTEL_EXPORTER_OTLP_LOGS_ENDPOINT --set controller.extraEnv[0].value=https://c/v1/logs?key=x" \
    "--set telemetry.extraEnv[0].name=OTEL_EXPORTER_OTLP_TRACES_ENDPOINT --set telemetry.extraEnv[0].value=https://c/\$(STREAMS_API_TOKEN)/v1/traces" \
    "--set controller.extraEnv[0].name=otel_resource_attributes_extra --set controller.extraEnv[0].value=k=\$(STREAMS_API_TOKEN)" \
    "--set telemetry.extraEnv[0].name=otel_traces_sampler --set telemetry.extraEnv[0].value=always_off" \
    "--set controller.extraEnv[0].name=OTEL_TOKEN --set controller.extraEnv[0].valueFrom.secretKeyRef.name=s --set controller.extraEnv[0].valueFrom.secretKeyRef.key=k --set controller.extraEnv[1].name=OTEL_EXPORTER_OTLP_TRACES_ENDPOINT --set controller.extraEnv[1].value=https://c/\$(OTEL_TOKEN)/v1/traces" \
    "--set controller.extraEnv[0].name=OTEL_TOKEN --set controller.extraEnv[0].valueFrom.secretKeyRef.name=s --set controller.extraEnv[0].valueFrom.secretKeyRef.key=k --set controller.extraEnv[1].name=TOKEN_COPY --set controller.extraEnv[1].value=\$(OTEL_TOKEN) --set controller.extraEnv[2].name=OTEL_EXPORTER_OTLP_ENDPOINT --set controller.extraEnv[2].value=https://c/\$(TOKEN_COPY)" \
    "--set controller.extraEnv[0].name=OTEL_EXPORTER_OTLP_TRACES_HEADERS --set controller.extraEnv[0].value=Authorization=Bearer%20\$(STREAMS_API_TOKEN)" \
    "--set controller.extraEnv[0].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[0].value=token=\$(STREAMS_API_TOKEN)" \
    "--set controller.extraEnv[0].name=COPY --set controller.extraEnv[0].value=\$(STREAMS_REPOSITORY_PASSWORD) --set controller.extraEnv[1].name=otel_service_name --set controller.extraEnv[1].value=\$(COPY)" \
    "--set controller.extraEnv[0].name=JAVA_TOOL_OPTIONS --set controller.extraEnv[0].value=-Dx=\$(STREAMS_API_TOKEN)" \
    "--set controller.javaOptions=-Dproxy.password=\$(STREAMS_REPOSITORY_PASSWORD)" \
    "--set telemetry.resourceAttributes.leak=\$(STREAMS_API_TOKEN)" \
    "--set telemetry.otlp.endpoint=https://c:4318/\$(STREAMS_API_TOKEN)" \
    "--set telemetry.traces.samplerArg=\$(STREAMS_API_TOKEN)" \
    "--set controller.extraEnv[0].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[0].value=x-tenant=\$(MY_POD_NAME)" \
    "--set controller.extraEnv[0].name=ALIAS --set controller.extraEnv[0].valueFrom.secretKeyRef.name=osstreams-api --set controller.extraEnv[0].valueFrom.secretKeyRef.key=token --set controller.extraEnv[1].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[1].value=t=\$(ALIAS)" \
    "--set controller.extraEnv[0].name=ALIAS --set controller.extraEnv[0].valueFrom.secretKeyRef.name=osstreams-api --set controller.extraEnv[0].valueFrom.secretKeyRef.key=token --set controller.extraEnv[1].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[1].value=Authorization=Bearer%20\$(ALIAS)" \
    "--set controller.extraEnv[0].name=P --set controller.extraEnv[0].valueFrom.secretKeyRef.name=osstreams-repository --set controller.extraEnv[0].valueFrom.secretKeyRef.key=password --set controller.extraEnv[1].name=JAVA_TOOL_OPTIONS --set controller.extraEnv[1].value=-Dx=\$(P)" \
    "--set controller.extraEnv[0].name=J --set controller.extraEnv[0].valueFrom.secretKeyRef.name=myjob-api-token-abcde12345 --set controller.extraEnv[0].valueFrom.secretKeyRef.key=token --set controller.extraEnv[1].name=OTEL_EXPORTER_OTLP_TRACES_HEADERS --set controller.extraEnv[1].value=Authorization=Bearer%20\$(J)" \
    "--set controller.extraEnv[0].name=LEAK --set controller.extraEnv[0].value=\$(STREAMS_API_TOKEN) --set controller.extraEnv[1].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[1].value=t=\$(LEAK) --set controller.extraEnv[2].name=LEAK --set controller.extraEnv[2].value=harmless" \
    "--set controller.extraEnv[0].name=OTEL_TOKEN --set controller.extraEnv[0].valueFrom.secretKeyRef.name=s --set controller.extraEnv[0].valueFrom.secretKeyRef.key=k --set controller.extraEnv[1].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[1].value=x-key=literal123\\,Authorization=Bearer%20\$(OTEL_TOKEN)" \
    "--set controller.extraEnv[0].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[0].value=Authorization=Bearer%20\$(OTEL_TOKEN) --set controller.extraEnv[1].name=OTEL_TOKEN --set controller.extraEnv[1].valueFrom.secretKeyRef.name=s --set controller.extraEnv[1].valueFrom.secretKeyRef.key=k" \
    "--set controller.extraEnv[0].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[0].value=Authorization=Bearer%20\$(UNDEFINED_TOKEN)" \
    "--set telemetry.extraEnv[0].name=OTEL_TRACES_SAMPLER --set telemetry.extraEnv[0].value=always_off"; do
  args=(--set telemetry.enabled=true)
  case $bad in
    *endpoint=*) ;;
    "") ;;
    *) args+=(--set telemetry.otlp.endpoint=http://c:4318) ;;
  esac
  # shellcheck disable=SC2086
  if out=$("$HELM" template osstreams "$CHART" --namespace streams "${args[@]}" $bad 2>&1); then
    echo "the chart accepts telemetry with '$bad'" >&2
    exit 1
  fi
  grep -qiE "telemetry|headers|endpoint|otel" <<<"$out" || { echo "$out" >&2; exit 1; }
  echo "  ${bad:-no endpoint}: refused"
done

# The same rules with telemetry off: an agent of the user's own must not get
# the controller's credentials either.
echo "== telemetry settings the chart refuses with telemetry off"
for bad in "--set controller.extraEnv[0].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[0].value=token=\$(STREAMS_API_TOKEN)" \
    "--set controller.extraEnv[0].name=JAVA_TOOL_OPTIONS --set controller.extraEnv[0].value=-Dx=\$(STREAMS_API_TOKEN)" \
    "--set controller.extraEnv[0].name=OTEL_TOKEN --set controller.extraEnv[0].valueFrom.secretKeyRef.name=s --set controller.extraEnv[0].valueFrom.secretKeyRef.key=k --set controller.extraEnv[1].name=OTEL_EXPORTER_OTLP_ENDPOINT --set controller.extraEnv[1].value=https://c/\$(OTEL_TOKEN)" \
    "--set controller.extraEnv[0].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[0].value=api-key=x" \
    "--set controller.extraEnv[0].name=ALIAS --set controller.extraEnv[0].valueFrom.secretKeyRef.name=osstreams-api --set controller.extraEnv[0].valueFrom.secretKeyRef.key=token --set controller.extraEnv[1].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[1].value=t=\$(ALIAS)" \
    "--set controller.extraEnv[0].name=LEAK --set controller.extraEnv[0].value=\$(STREAMS_API_TOKEN) --set controller.extraEnv[1].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[1].value=t=\$(LEAK) --set controller.extraEnv[2].name=LEAK --set controller.extraEnv[2].value=harmless" \
    "--set controller.javaOptions=-Dotel.exporter.otlp.headers=api-key=x"; do
  # shellcheck disable=SC2086
  if out=$("$HELM" template osstreams "$CHART" --namespace streams $bad 2>&1); then
    echo "the chart accepts, telemetry off, '$bad'" >&2
    exit 1
  fi
  grep -qE "credential|secret|otel" <<<"$out" || { echo "$out" >&2; exit 1; }
  echo "  ${bad}: refused"
done

# References that the chart accepts, telemetry off and on: an agent of the
# user's own that reaches a collector on the node ($(HOST_IP)) with the pod's
# name as a resource attribute, and OTLP headers built from a secret.
echo "== telemetry references the chart accepts"
AGENT="--set controller.javaOptions=-javaagent:/agent/opentelemetry-javaagent.jar
  --set controller.extraEnv[0].name=HOST_IP --set controller.extraEnv[0].valueFrom.fieldRef.fieldPath=status.hostIP
  --set controller.extraEnv[1].name=OTEL_EXPORTER_OTLP_ENDPOINT --set controller.extraEnv[1].value=http://\$(HOST_IP):4318
  --set controller.extraEnv[2].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[2].value=k8s.pod.name=\$(MY_POD_NAME)"
NODE="--set telemetry.enabled=true --set telemetry.otlp.endpoint=http://c:4318
  --set controller.javaOptions=-javaagent:/agent/opentelemetry-javaagent.jar
  --set telemetry.extraEnv[0].name=HOST_IP --set telemetry.extraEnv[0].valueFrom.fieldRef.fieldPath=status.hostIP
  --set telemetry.extraEnv[1].name=OTEL_EXPORTER_OTLP_TRACES_ENDPOINT --set telemetry.extraEnv[1].value=http://\$(HOST_IP):4318/v1/traces"
HEADERS="--set controller.extraEnv[0].name=OTEL_TOKEN --set controller.extraEnv[0].valueFrom.secretKeyRef.name=s
  --set controller.extraEnv[0].valueFrom.secretKeyRef.key=k --set controller.extraEnv[1].name=OTEL_EXPORTER_OTLP_TRACES_HEADERS
  --set controller.extraEnv[1].value=Authorization=Bearer%20\$(OTEL_TOKEN)"
# In Kubernetes' order: a reference to a name defined after it, or not at
# all, stays as it is; a name defined again before the reference is the one
# expanded. Headers from two secrets, or all of them from one.
LATER="--set controller.extraEnv[0].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[0].value=t=\$(LEAK) --set controller.extraEnv[1].name=LEAK --set controller.extraEnv[1].value=\$(STREAMS_API_TOKEN)"
UNDEFINED="--set controller.extraEnv[0].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[0].value=t=\$(NOT_DEFINED)"
REDEFINED="--set controller.extraEnv[0].name=LEAK --set controller.extraEnv[0].value=\$(STREAMS_API_TOKEN) --set controller.extraEnv[1].name=LEAK --set controller.extraEnv[1].value=harmless
  --set controller.extraEnv[2].name=OTEL_RESOURCE_ATTRIBUTES --set controller.extraEnv[2].value=t=\$(LEAK)"
TWO="--set controller.extraEnv[0].name=T1 --set controller.extraEnv[0].valueFrom.secretKeyRef.name=s --set controller.extraEnv[0].valueFrom.secretKeyRef.key=a
  --set controller.extraEnv[1].name=T2 --set controller.extraEnv[1].valueFrom.secretKeyRef.name=s --set controller.extraEnv[1].valueFrom.secretKeyRef.key=b
  --set controller.extraEnv[2].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[2].value=a=\$(T1)\\,b=Bearer%20\$(T2)"
WHOLE="--set controller.extraEnv[0].name=H --set controller.extraEnv[0].valueFrom.secretKeyRef.name=s --set controller.extraEnv[0].valueFrom.secretKeyRef.key=headers
  --set controller.extraEnv[1].name=OTEL_EXPORTER_OTLP_HEADERS --set controller.extraEnv[1].value=\$(H)"
for good in "$AGENT" "$NODE" "$HEADERS" "$HEADERS --set telemetry.enabled=true --set telemetry.otlp.endpoint=http://c:4318" \
    "$LATER" "$UNDEFINED" "$REDEFINED" "$TWO" "$WHOLE"; do
  # shellcheck disable=SC2086
  out=$("$HELM" template osstreams "$CHART" --namespace streams $good 2>&1) \
    || { echo "the chart refuses '$good':" >&2; echo "$out" >&2; exit 1; }
  echo "  $(tr -s ' \n' ' ' <<<"$good" | cut -c1-150)...: accepted"
done

# Data-plane durations that would not work: the chart refuses them.
echo "== data-plane durations the chart refuses"
for bad in "renewBefore=720h" "caDuration=960h" "caDuration=1920h" "caDuration=115200m"; do
  if out=$("$HELM" template osstreams "$CHART" --namespace streams \
      --set tls.dataPlane.enabled=true --set "tls.dataPlane.$bad" 2>&1); then
    echo "the chart accepts tls.dataPlane.$bad" >&2
    exit 1
  fi
  grep -q "tls.dataPlane" <<<"$out" || { echo "$out" >&2; exit 1; }
  echo "  tls.dataPlane.$bad: refused"
done
if out=$("$HELM" template osstreams "$CHART" --namespace streams \
    --set tls.dataPlane.enabled=true --set tls.dataPlane.crlDuration=9m 2>&1); then
  echo "the chart accepts tls.dataPlane.crlDuration=9m" >&2
  exit 1
fi
grep -q "crlDuration" <<<"$out" || { echo "$out" >&2; exit 1; }
echo "  tls.dataPlane.crlDuration=9m: refused"
# Twice the sum (720h + 240h + 300 s) is enough; caOverlap 0s (an emergency rotation) too.
"$HELM" template osstreams "$CHART" --namespace streams --set tls.dataPlane.enabled=true \
  --set tls.dataPlane.caDuration=115210m --set tls.dataPlane.caOverlap=0s >/dev/null

# The chart must not render anything that a supported Kubernetes no longer
# serves (kubeconform would also reject these, this names them).
if grep -h '^apiVersion:' "$OUT"/rendered/*.yaml | grep -E 'v1beta1|v1alpha1'; then
  echo "beta or alpha API versions in the rendered chart" >&2
  exit 1
fi

echo "OK"
