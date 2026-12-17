{{/* SPDX-License-Identifier: Apache-2.0 */}}

{{- define "osstreams.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "osstreams.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{/* Cluster-scoped objects are shared by every release: qualify them with the namespace. */}}
{{- define "osstreams.clusterName" -}}
{{- printf "%s-%s" (include "osstreams.fullname" .) .Release.Namespace | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "osstreams.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{/*
Labels of the chart's objects. They deliberately avoid the `app: streams` and
`svc: ...` labels that the controller uses to find the objects it creates.
*/}}
{{- define "osstreams.labels" -}}
helm.sh/chart: {{ include "osstreams.chart" . }}
{{ include "osstreams.selectorLabels" . }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: osstreams
{{- end -}}

{{- define "osstreams.selectorLabels" -}}
app.kubernetes.io/name: {{ include "osstreams.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "osstreams.controllerSelectorLabels" -}}
{{ include "osstreams.selectorLabels" . }}
app.kubernetes.io/component: controller
{{- end -}}

{{- define "osstreams.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- default (include "osstreams.fullname" .) .Values.serviceAccount.name -}}
{{- else -}}
{{- required "serviceAccount.name is required when serviceAccount.create is false" .Values.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{/* Image reference from `image` merged with an override dict: (dict "root" . "override" X). */}}
{{- define "osstreams.image" -}}
{{- $img := merge (deepCopy (default dict .override)) .root.Values.image -}}
{{- if $img.registry -}}
{{- printf "%s/%s:%s" $img.registry $img.repository ($img.tag | toString) -}}
{{- else -}}
{{- printf "%s:%s" $img.repository ($img.tag | toString) -}}
{{- end -}}
{{- end -}}

{{- define "osstreams.pullPolicy" -}}
{{- $img := merge (deepCopy (default dict .override)) .root.Values.image -}}
{{- $img.pullPolicy -}}
{{- end -}}

{{/* The secret with the password of the bundle repository (key "password"). */}}
{{- define "osstreams.repositorySecretName" -}}
{{- default (printf "%s-repository" (include "osstreams.fullname" .)) .Values.repository.auth.existingSecret -}}
{{- end -}}

{{/* The secret with the token of the REST API (key "token"). */}}
{{- define "osstreams.apiSecretName" -}}
{{- default (printf "%s-api" (include "osstreams.fullname" .)) .Values.api.auth.existingSecret -}}
{{- end -}}

{{/* The consistent region operators' service account. */}}
{{- define "osstreams.operatorServiceAccountName" -}}
{{- if .Values.consistentRegionOperators.serviceAccount.create -}}
{{- default (printf "%s-consistent-region-operator" (include "osstreams.fullname" .)) .Values.consistentRegionOperators.serviceAccount.name -}}
{{- else -}}
{{- required "consistentRegionOperators.serviceAccount.name is required when consistentRegionOperators.serviceAccount.create is false" .Values.consistentRegionOperators.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{/* True (non-empty) if the certificates come from cert-manager. */}}
{{- define "osstreams.tlsCertManager" -}}
{{- if and (not .Values.tls.existingSecret) .Values.tls.certManager.issuerRef.name -}}true{{- end -}}
{{- end -}}

{{/*
The TLS secret of the controller's REST API and the bundle repository (keys
tls.crt, tls.key and ca.crt): the user's, cert-manager's or the chart's.
cert-manager's has a name of its own, so that switching between the chart's
and cert-manager's never has two owners of one secret.
*/}}
{{- define "osstreams.tlsSecretName" -}}
{{- if .Values.tls.existingSecret -}}
{{- .Values.tls.existingSecret -}}
{{- else if include "osstreams.tlsCertManager" . -}}
{{- printf "%s-tls-cm" (include "osstreams.fullname" .) -}}
{{- else -}}
{{- printf "%s-tls" (include "osstreams.fullname" .) -}}
{{- end -}}
{{- end -}}

{{/*
The TLS secret of the consistent region operators: the user's, cert-manager's
or the chart's; with tls.existingSecret and no tls.operators.existingSecret,
the controller's (shared).
*/}}
{{- define "osstreams.tlsOperatorSecretName" -}}
{{- if .Values.tls.existingSecret -}}
{{- default .Values.tls.existingSecret .Values.tls.operators.existingSecret -}}
{{- else if include "osstreams.tlsCertManager" . -}}
{{- printf "%s-tls-operators-cm" (include "osstreams.fullname" .) -}}
{{- else -}}
{{- printf "%s-tls-operators" (include "osstreams.fullname" .) -}}
{{- end -}}
{{- end -}}

{{/* The secret of the chart's own CA: its certificate and key, which no pod mounts. */}}
{{- define "osstreams.tlsCASecretName" -}}
{{- printf "%s-tls-ca" (include "osstreams.fullname" .) -}}
{{- end -}}

{{/*
The data-plane CA's Secret: the controller makes it (no pod mounts it).
*/}}
{{- define "osstreams.dataPlaneCASecretName" -}}
{{- printf "%s-data-plane-ca" (include "osstreams.fullname" .) -}}
{{- end -}}

{{/*
The ConfigMap of the data plane's CRLs: the controller makes it, every PE pod
mounts it (a CRL is public).
*/}}
{{- define "osstreams.dataPlaneCRLConfigMapName" -}}
{{- printf "%s-data-plane-crl" (include "osstreams.fullname" .) -}}
{{- end -}}

{{/*
The ValidatingAdmissionPolicy of the data plane's Secrets, and its binding
(cluster-scoped: of the release's namespace too).
*/}}
{{- define "osstreams.dataPlanePolicyName" -}}
{{- printf "%s-%s-data-plane-secrets" .Release.Namespace (include "osstreams.fullname" .) | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{/*
A duration of the chart's values (a number and h, m or s), in seconds.
*/}}
{{- define "osstreams.seconds" -}}
{{- $v := toString . -}}
{{- $n := trimSuffix "s" (trimSuffix "m" (trimSuffix "h" $v)) | int64 -}}
{{- if hasSuffix "h" $v -}}{{ mul $n 3600 }}{{- else if hasSuffix "m" $v -}}{{ mul $n 60 }}{{- else -}}{{ $n }}{{- end -}}
{{- end -}}

{{/*
The data plane's durations that would not work: a certificate due for
renewal as soon as it is issued; a CA valid less than twice a certificate's
validity, its renewal and the switch delay (the controller would make new CAs
too often; it uses twice that sum then).
*/}}
{{- define "osstreams.checkDataPlane" -}}
{{- $dp := .Values.tls.dataPlane -}}
{{- $cert := include "osstreams.seconds" $dp.certDuration | int64 -}}
{{- $before := include "osstreams.seconds" $dp.renewBefore | int64 -}}
{{- $ca := include "osstreams.seconds" $dp.caDuration | int64 -}}
{{- $switch := int64 $dp.caSwitchDelaySeconds -}}
{{- if ge $before $cert -}}
{{- fail "tls.dataPlane.renewBefore must be less than tls.dataPlane.certDuration" -}}
{{- end -}}
{{- if lt $ca (mul 2 (add $cert $before $switch)) -}}
{{- fail "tls.dataPlane.caDuration must be at least twice certDuration + renewBefore + caSwitchDelaySeconds: the CA must outlive the certificates it issues" -}}
{{- end -}}
{{- $crl := include "osstreams.seconds" $dp.crlDuration | int64 -}}
{{- if lt $crl 600 -}}
{{- fail "tls.dataPlane.crlDuration must be at least 10m: the PEs need the next CRL before it expires" -}}
{{- end -}}
{{- end -}}

{{/*
The DNS names of the controller's certificate (the chart's or
cert-manager's), one per line: what the PEs and the controller dial
(streams-api.<namespace>), and the other names of the service.
*/}}
{{- define "osstreams.tlsDnsNames" -}}
{{- $ns := .Release.Namespace -}}
{{- $domain := .Values.tls.clusterDomain -}}
streams-api
streams-api.{{ $ns }}
streams-api.{{ $ns }}.svc
streams-api.{{ $ns }}.svc.{{ $domain }}
{{- end -}}

{{/*
The DNS names of the operators' certificate: the PEs reach the API of a
job's consistent region operator as
streams-<job>-consistentregion-api.<namespace>.svc, which the wildcard
covers (a wildcard is one label).
*/}}
{{- define "osstreams.tlsOperatorDnsNames" -}}
{{- $ns := .Release.Namespace -}}
{{- $domain := .Values.tls.clusterDomain -}}
*.{{ $ns }}.svc
*.{{ $ns }}.svc.{{ $domain }}
{{- end -}}

{{/*
A duration of the values (a number and ms, s or m) in milliseconds, as the OTEL_*
variables want them.
*/}}
{{- define "osstreams.durationMillis" -}}
{{- $d := toString . -}}
{{- if regexMatch "^[0-9]+ms$" $d -}}
{{- trimSuffix "ms" $d -}}
{{- else if regexMatch "^[0-9]+s$" $d -}}
{{- mul (trimSuffix "s" $d | atoi) 1000 -}}
{{- else if regexMatch "^[0-9]+m$" $d -}}
{{- mul (trimSuffix "m" $d | atoi) 60000 -}}
{{- else -}}
{{- fail (printf "%s: a duration is a number and ms, s or m" $d) -}}
{{- end -}}
{{- end -}}

{{/*
The telemetry of the controller (telemetry.enabled): the standard OTEL_* variables, which the
controller gives its consistent region operators too (OTEL_* and STREAMS_TELEMETRY*, as the pod
spec has them: the headers stay a reference to their secret), and the resource of its own.
*/}}
{{- define "osstreams.telemetryEnv" -}}
{{- $t := .Values.telemetry -}}
{{- if not $t.otlp.endpoint -}}
{{- fail "telemetry.enabled: set telemetry.otlp.endpoint, the collector's OTLP/HTTP endpoint" -}}
{{- end -}}
{{- if and $t.otlp.ca.configMap $t.otlp.ca.secret -}}
{{- fail "telemetry.otlp.ca: set configMap or secret, not both" -}}
{{- end -}}
{{- $chartVars := list "STREAMS_TELEMETRY" "STREAMS_TELEMETRY_K8S_SPANS" "STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES" "OTEL_EXPORTER_OTLP_ENDPOINT" "OTEL_EXPORTER_OTLP_PROTOCOL" "OTEL_EXPORTER_OTLP_COMPRESSION" "OTEL_EXPORTER_OTLP_HEADERS" "OTEL_EXPORTER_OTLP_CERTIFICATE" "OTEL_EXPORTER_OTLP_CLIENT_CERTIFICATE" "OTEL_EXPORTER_OTLP_CLIENT_KEY" "OTEL_TRACES_EXPORTER" "OTEL_TRACES_SAMPLER" "OTEL_TRACES_SAMPLER_ARG" "OTEL_METRICS_EXPORTER" "OTEL_METRIC_EXPORT_INTERVAL" "OTEL_LOGS_EXPORTER" "OTEL_SERVICE_NAME" "OTEL_RESOURCE_ATTRIBUTES" "MY_POD_UID" "MY_NODE_NAME" -}}
{{- range $t.extraEnv -}}
{{- if has (upper (toString .name)) $chartVars -}}
{{- fail (printf "telemetry.extraEnv: the chart sets %s (a variable may not be given twice): use the telemetry values" .name) -}}
{{- end -}}
{{- end -}}
- name: STREAMS_TELEMETRY
  value: "true"
- name: STREAMS_TELEMETRY_K8S_SPANS
  value: {{ $t.traces.kubernetesApiSpans | quote }}
- name: OTEL_EXPORTER_OTLP_ENDPOINT
  value: {{ $t.otlp.endpoint | quote }}
- name: OTEL_EXPORTER_OTLP_PROTOCOL
  value: {{ $t.otlp.protocol | quote }}
{{- with $t.otlp.compression }}
- name: OTEL_EXPORTER_OTLP_COMPRESSION
  value: {{ . | quote }}
{{- end }}
{{- with $t.otlp.headers.secret }}
# The headers (an API key, say): a reference to their secret, never the value.
- name: OTEL_EXPORTER_OTLP_HEADERS
  valueFrom:
    secretKeyRef:
      name: {{ . }}
      key: {{ $t.otlp.headers.key }}
{{- end }}
{{- if or $t.otlp.ca.configMap $t.otlp.ca.secret }}
- name: OTEL_EXPORTER_OTLP_CERTIFICATE
  value: /etc/streams/telemetry/ca/ca.crt
{{- end }}
{{- if $t.otlp.clientCertificate.secret }}
- name: OTEL_EXPORTER_OTLP_CLIENT_CERTIFICATE
  value: /etc/streams/telemetry/client/tls.crt
- name: OTEL_EXPORTER_OTLP_CLIENT_KEY
  value: /etc/streams/telemetry/client/tls.key
{{- end }}
- name: OTEL_TRACES_EXPORTER
  value: {{ ternary "otlp" "none" $t.traces.enabled | quote }}
- name: OTEL_TRACES_SAMPLER
  value: {{ $t.traces.sampler | quote }}
{{- with $t.traces.samplerArg }}
- name: OTEL_TRACES_SAMPLER_ARG
  value: {{ . | quote }}
{{- end }}
- name: OTEL_METRICS_EXPORTER
  value: {{ ternary "otlp" "none" $t.metrics.enabled | quote }}
- name: OTEL_METRIC_EXPORT_INTERVAL
  value: {{ include "osstreams.durationMillis" $t.metrics.exportInterval | quote }}
# The controller exports no logs: the collector reads the pods' logs.
- name: OTEL_LOGS_EXPORTER
  value: "none"
{{- if $t.resourceAttributes }}
- name: STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES
  value: {{ include "osstreams.resourceAttributes" $t.resourceAttributes | quote }}
{{- end }}
# The controller's resource: its service, its pod (downward API).
- name: MY_POD_UID
  valueFrom:
    fieldRef:
      fieldPath: metadata.uid
- name: MY_NODE_NAME
  valueFrom:
    fieldRef:
      fieldPath: spec.nodeName
- name: OTEL_SERVICE_NAME
  value: osstreams-controller
- name: OTEL_RESOURCE_ATTRIBUTES
  value: {{ printf "%sk8s.namespace.name=$(MY_POD_NAMESPACE),k8s.pod.name=$(MY_POD_NAME),k8s.pod.uid=$(MY_POD_UID),k8s.node.name=$(MY_NODE_NAME),k8s.container.name=controller,k8s.deployment.name=%s" (ternary "$(STREAMS_TELEMETRY_RESOURCE_ATTRIBUTES)," "" (not (empty $t.resourceAttributes))) (include "osstreams.fullname" .) | quote }}
{{- with $t.extraEnv }}
{{ toYaml . }}
{{- end }}
{{- end -}}

{{/*
The controller's own variables (the telemetry's and controller.extraEnv follow): a helper, so that
the telemetry guards know which of them come from a secret (osstreams.telemetryGuards).
*/}}
{{- define "osstreams.controllerEnv" -}}
- name: MY_POD_NAME
  valueFrom:
    fieldRef:
      fieldPath: metadata.name
- name: MY_POD_NAMESPACE
  valueFrom:
    fieldRef:
      fieldPath: metadata.namespace
- name: STREAMS_SERVICE_ACCOUNT
  valueFrom:
    fieldRef:
      fieldPath: spec.serviceAccountName
- name: STREAMS_LOG_LEVEL
  value: {{ .Values.controller.logLevel | quote }}
- name: STREAMS_RUNTIME_IMAGE
  value: {{ include "osstreams.image" (dict "root" . "override" .Values.processingElements.image) | quote }}
- name: STREAMS_IMAGE_PULL_POLICY
  value: {{ .Values.processingElements.imagePullPolicy | quote }}
# The controller's own image: the init containers that pull the
# bundles of PE pods run it (its streams-k8s-bundle-pull is the
# controller's version), whatever image the PEs run.
- name: STREAMS_CONTROLLER_IMAGE
  value: {{ include "osstreams.image" (dict "root" . "override" .Values.controller.image) | quote }}
- name: STREAMS_PE_PULL_BUNDLES
  value: {{ .Values.processingElements.pullBundles | quote }}
{{- with .Values.processingElements.allocator }}
# The heap allocator of the PEs (their STREAMS_ALLOCATOR).
- name: STREAMS_PE_ALLOCATOR
  value: {{ . | quote }}
{{- end }}
# The bundle repository's password: the controller's, and the
# secret that the PE pods get it from.
- name: STREAMS_REPOSITORY_SECRET
  value: {{ include "osstreams.repositorySecretName" . | quote }}
- name: STREAMS_REPOSITORY_PASSWORD
  valueFrom:
    secretKeyRef:
      name: {{ include "osstreams.repositorySecretName" . }}
      key: password
# The instance's token of the REST API, which may do anything,
# and the secret that the consistent region operators get it from
# (and the PE pods, without job tokens).
- name: STREAMS_API_SECRET
  value: {{ include "osstreams.apiSecretName" . | quote }}
- name: STREAMS_API_TOKEN
  valueFrom:
    secretKeyRef:
      name: {{ include "osstreams.apiSecretName" . }}
      key: token
# Whether each job gets a token of its own, which its PEs get
# instead of the instance's.
- name: STREAMS_API_JOB_TOKENS
  value: {{ .Values.api.auth.jobTokens | quote }}
{{- if .Values.tls.enabled }}
# TLS: the certificate and key of the REST API, the CA that the
# bundle repository's certificate (the same) chains to (the
# controller publishes it, and the operators' CA, to the PEs in
# the config map streams-tls-ca-bundle), the secret of the
# consistent region operators (they mount its tls.crt and
# tls.key), and how long a server keeps its certificate when the
# secret has one of a new CA.
- name: STREAMS_TLS_SECRET
  value: {{ include "osstreams.tlsSecretName" . | quote }}
- name: STREAMS_TLS_CERT_FILE
  value: /etc/streams/tls/tls.crt
- name: STREAMS_TLS_KEY_FILE
  value: /etc/streams/tls/tls.key
- name: STREAMS_TLS_CA_FILE
  value: /etc/streams/tls/ca.crt
- name: STREAMS_TLS_OPERATOR_SECRET
  value: {{ include "osstreams.tlsOperatorSecretName" . | quote }}
{{- if ne (include "osstreams.tlsOperatorSecretName" .) (include "osstreams.tlsSecretName" .) }}
- name: STREAMS_TLS_OPERATOR_CA_FILE
  value: /etc/streams/tls-operators/ca.crt
{{- end }}
- name: STREAMS_TLS_CA_SWITCH_DELAY
  value: {{ .Values.tls.caSwitchDelaySeconds | quote }}
{{- end }}
# The data plane: whether the connections between PEs use TLS,
# the Secret of its CA (the controller makes it), and the
# validity and renewal of the certificates.
- name: STREAMS_DATA_TLS
  value: {{ .Values.tls.dataPlane.enabled | quote }}
- name: STREAMS_DATA_TLS_CA_SECRET
  value: {{ include "osstreams.dataPlaneCASecretName" . | quote }}
- name: STREAMS_DATA_TLS_CRL_CONFIG_MAP
  value: {{ include "osstreams.dataPlaneCRLConfigMapName" . | quote }}
{{- if .Values.tls.dataPlane.enabled }}
{{- include "osstreams.checkDataPlane" . }}
- name: STREAMS_DATA_TLS_CERT_DURATION
  value: {{ .Values.tls.dataPlane.certDuration | quote }}
- name: STREAMS_DATA_TLS_RENEW_BEFORE
  value: {{ .Values.tls.dataPlane.renewBefore | quote }}
- name: STREAMS_DATA_TLS_CA_DURATION
  value: {{ .Values.tls.dataPlane.caDuration | quote }}
- name: STREAMS_DATA_TLS_CA_OVERLAP
  value: {{ .Values.tls.dataPlane.caOverlap | quote }}
- name: STREAMS_DATA_TLS_SWITCH_DELAY
  value: {{ .Values.tls.dataPlane.caSwitchDelaySeconds | quote }}
- name: STREAMS_DATA_TLS_CRL_DURATION
  value: {{ .Values.tls.dataPlane.crlDuration | quote }}
{{- with .Values.tls.dataPlane.caRotation }}
- name: STREAMS_DATA_TLS_CA_ROTATION
  value: {{ . | quote }}
{{- end }}
{{- end }}
# The consistent region operators' service account, and the
# secrets that no job may name (its PEs would mount them, or the
# controller would send them to the job's URL), besides those
# above and the chart's labeled ones.
- name: STREAMS_OPERATOR_SERVICE_ACCOUNT
  value: {{ include "osstreams.operatorServiceAccountName" . | quote }}
- name: STREAMS_PROTECTED_SECRETS
  value: {{ include "osstreams.tlsCASecretName" . | quote }}
{{- with .Values.controller.checkpointHostPath }}
- name: STREAMS_CHECKPOINT_PATH
  value: {{ . | quote }}
{{- end }}
{{- with .Values.controller.dataHostPath }}
- name: STREAMS_DATA_PATH
  value: {{ . | quote }}
{{- end }}
{{- with .Values.controller.insecureRegistries }}
- name: STREAMS_INSECURE_REGISTRIES
  value: {{ join "," . | quote }}
{{- end }}
{{- with .Values.controller.registryCA }}
{{- if and .configMap .secret }}
{{- fail "controller.registryCA: set configMap or secret, not both" }}
{{- end }}
{{- if or .configMap .secret }}
# The registries' CA certificates: the controller's, and the
# config map or secret that it mounts into the init containers
# of the PE pods.
- name: STREAMS_REGISTRY_CA_FILE
  value: /etc/streams/registry-ca/ca.crt
{{- if .configMap }}
- name: STREAMS_REGISTRY_CA_CONFIG_MAP
  value: {{ .configMap | quote }}
{{- else }}
- name: STREAMS_REGISTRY_CA_SECRET
  value: {{ .secret | quote }}
{{- end }}
- name: STREAMS_REGISTRY_CA_KEY
  value: {{ .key | quote }}
{{- end }}
{{- end }}
{{- with .Values.controller.registryProxy.httpsProxy }}
- name: STREAMS_REGISTRY_HTTPS_PROXY
  value: {{ . | quote }}
{{- end }}
{{- with .Values.controller.registryProxy.noProxy }}
- name: STREAMS_REGISTRY_NO_PROXY
  value: {{ . | quote }}
{{- end }}
{{- end -}}

{{/*
The names of the variables that a value refers to, $(NAME), as Kubernetes expands them ($$ is a $,
not a reference), as JSON.
*/}}
{{- define "osstreams.envRefs" -}}
{{- $refs := list -}}
{{- range regexFindAll `\$\([^)]*\)` (replace "$$" "" (toString .)) -1 -}}
{{- $refs = append $refs (trimSuffix ")" (trimPrefix "$(" .)) -}}
{{- end -}}
{{- toJson $refs -}}
{{- end -}}

{{/*
The credentials of the collector (an API key in the OTLP headers, a password in the endpoint) never
as literal values of the controller's Deployment, which anyone who may read it sees, and no
credential of the controller sent to the collector or put in a URL. Checked whether telemetry is on
or not, whatever the case of the names and . or - for _ in them (the SDK reads
otel.exporter.otlp.headers and otel_exporter_otlp_headers as OTEL_EXPORTER_OTLP_HEADERS):

 - In telemetry.extraEnv and controller.extraEnv: an endpoint (OTEL_*ENDPOINT) has no user
   information, query or fragment; and no value, nor controller.javaOptions, sets the SDK's system
   properties (-Dotel.*, -DOTEL-*: they would bypass these rules).
 - telemetry.otlp.endpoint and telemetry.traces.samplerArg refer to no variable ($(NAME)).
 - Among the controller's variables as the chart renders them, in their order
   (osstreams.checkTelemetryEnv): the OTLP headers come from a secret; no OTEL_*,
   STREAMS_TELEMETRY*, JAVA_TOOL_OPTIONS, JDK_JAVA_OPTIONS or _JAVA_OPTIONS value refers to a
   credential of the controller; no OTEL_*ENDPOINT refers to a variable from a secret. Any other
   reference is allowed: a field of the pod ($(HOST_IP) for a collector on the node), a value, a
   secret in the headers (Authorization=Bearer%20$(OTEL_TOKEN)).

The credentials of the controller: the variables that the chart gives it from a secret
(STREAMS_API_TOKEN, STREAMS_REPOSITORY_PASSWORD, the OTLP headers), and any variable, whatever its
name, from a secret of the installation (osstreams.protectedSecrets) or one named as a job's token
or data-plane TLS secret.

The chart cannot see the values it does not render: those of a config map or secret that a
variable refers to, envFrom, an @argfile of the JVM's options, a Deployment edited after the
install.
*/}}
{{- define "osstreams.telemetryGuards" -}}
{{- $sysprops := "(?i)-Dotel[._-]" -}}
{{- if regexMatch $sysprops (toString (default "" .Values.controller.javaOptions)) -}}
{{- fail "controller.javaOptions: no -Dotel.* system properties: configure the telemetry with the telemetry values (its headers from a secret), or an agent of your own with OTEL_* variables" -}}
{{- end -}}
{{- range concat .Values.telemetry.extraEnv .Values.controller.extraEnv -}}
{{- $name := upper (toString .name) | replace "." "_" | replace "-" "_" -}}
{{- $value := toString (default "" .value) -}}
{{- if and (regexMatch "^OTEL_.*ENDPOINT$" $name) (regexMatch "@|[?#]" $value) -}}
{{- fail (printf "%s: an endpoint without user information, query or fragment (credentials go in the headers, from a secret)" .name) -}}
{{- end -}}
{{- if regexMatch $sysprops $value -}}
{{- fail (printf "%s: no -Dotel.* system properties: configure the telemetry with the telemetry values (its headers from a secret), or an agent of your own with OTEL_* variables" .name) -}}
{{- end -}}
{{- end -}}
{{- if contains "$(" (toString (default "" .Values.telemetry.otlp.endpoint)) -}}
{{- fail "telemetry.otlp.endpoint: no $(NAME): it refers to no variable" -}}
{{- end -}}
{{- if contains "$(" (toString (default "" .Values.telemetry.traces.samplerArg)) -}}
{{- fail "telemetry.traces.samplerArg: no $(NAME): it refers to no variable" -}}
{{- end -}}
{{- /*
The controller's variables as rendered, in their order: its own, the telemetry's (the chart's,
then telemetry.extraEnv), the JVM's options, controller.extraEnv. The chart defines the first
$chart of them.
*/ -}}
{{- $protected := include "osstreams.protectedSecrets" . | fromJsonArray -}}
{{- $base := include "osstreams.controllerEnv" . | fromYamlArray -}}
{{- $env := $base -}}
{{- $chart := len $base -}}
{{- if .Values.telemetry.enabled -}}
{{- $telemetry := include "osstreams.telemetryEnv" . | fromYamlArray -}}
{{- $env = concat $env $telemetry -}}
{{- $chart = add $chart (sub (len $telemetry) (len (default list .Values.telemetry.extraEnv))) -}}
{{- end -}}
{{- with .Values.controller.javaOptions -}}
{{- $env = append $env (dict "name" "JDK_JAVA_OPTIONS" "value" (toString .)) -}}
{{- end -}}
{{- $env = concat $env (default list .Values.controller.extraEnv) -}}
{{- include "osstreams.checkTelemetryEnv" (dict "env" $env "chart" $chart "protected" $protected) -}}
{{- /* Checked too, though not rendered: telemetry.extraEnv with telemetry off, where it would be. */ -}}
{{- if and (not .Values.telemetry.enabled) .Values.telemetry.extraEnv -}}
{{- include "osstreams.checkTelemetryEnv" (dict "env" (concat $base .Values.telemetry.extraEnv) "chart" (len $base) "protected" $protected) -}}
{{- end -}}
{{- end -}}

{{/*
The secrets of the installation, by the names the templates give them, as JSON: the bundle
repository's password, the REST API's token, the TLS secrets (the controller's, the operators',
the CA's) and the data plane's CA. A variable from one of them is a credential of the controller,
whatever its name.
*/}}
{{- define "osstreams.protectedSecrets" -}}
{{- list (include "osstreams.repositorySecretName" .) (include "osstreams.apiSecretName" .) (include "osstreams.tlsSecretName" .) (include "osstreams.tlsOperatorSecretName" .) (include "osstreams.tlsCASecretName" .) (include "osstreams.dataPlaneCASecretName" .) | uniq | toJson -}}
{{- end -}}

{{/*
The telemetry checks of the controller's variables (dict: env, the variables in their order; chart,
how many of the first the chart defines; protected, osstreams.protectedSecrets), in the order in
which Kubernetes expands them: a $(NAME) is the variable NAME as defined before it (the last of
that name), and a name defined only after it, or not at all, stays as it is and carries nothing.
Each variable is a credential (its secret is one of the chart's own variables', a protected
secret, or one named as a job's token or data-plane TLS secret; or it refers to a credential) and
from a secret (any secretKeyRef, or it refers to such a variable).

 - No OTEL_*, STREAMS_TELEMETRY*, JAVA_TOOL_OPTIONS, JDK_JAVA_OPTIONS or _JAVA_OPTIONS value refers
   to a credential.
 - No OTEL_*ENDPOINT refers to a variable from a secret.
 - The OTLP headers (OTEL_EXPORTER_OTLP_*HEADERS) come from a secretKeyRef, or are a value whose
   every header (key=value, comma-separated) takes its value from a variable from a secret defined
   before it; never a config map, a plain value, nor a plain value beside a secret's.
*/}}
{{- define "osstreams.checkTelemetryEnv" -}}
{{- $protected := .protected -}}
{{- $chart := int .chart -}}
{{- $names := list -}}
{{- range .env -}}
{{- $names = append $names (toString .name) -}}
{{- end -}}
{{- $isCred := dict -}}
{{- $isSecret := dict -}}
{{- range $i, $e := .env -}}
{{- $var := toString $e.name -}}
{{- $name := upper $var | replace "." "_" | replace "-" "_" -}}
{{- $from := toString (dig "valueFrom" "secretKeyRef" "name" "" $e) -}}
{{- $value := toString (default "" $e.value) -}}
{{- /* Its references, as defined before it. */ -}}
{{- $credRefs := list -}}
{{- $secretRefs := list -}}
{{- $laterRefs := list -}}
{{- range include "osstreams.envRefs" $value | fromJsonArray -}}
{{- if hasKey $isCred . -}}
{{- if get $isCred . -}}
{{- $credRefs = append $credRefs . -}}
{{- end -}}
{{- if get $isSecret . -}}
{{- $secretRefs = append $secretRefs . -}}
{{- end -}}
{{- else if has . $names -}}
{{- $laterRefs = append $laterRefs . -}}
{{- end -}}
{{- end -}}
{{- if or (regexMatch "^(OTEL|STREAMS_TELEMETRY)" $name) (has $name (list "JAVA_TOOL_OPTIONS" "JDK_JAVA_OPTIONS" "_JAVA_OPTIONS")) -}}
{{- with $credRefs -}}
{{- fail (printf "%s refers to %s, a credential of the controller (or a variable that holds one): Kubernetes would put it there, and the telemetry or the JVM would send it" $var (first .)) -}}
{{- end -}}
{{- end -}}
{{- if regexMatch "^OTEL_.*ENDPOINT$" $name -}}
{{- with $secretRefs -}}
{{- fail (printf "%s refers to %s, a variable from a secret (or one that holds one): no secret in an endpoint's URL; credentials go in the headers" $var (first .)) -}}
{{- end -}}
{{- end -}}
{{- if and (regexMatch "^OTEL_EXPORTER_OTLP_([A-Z]+_)?HEADERS$" $name) (not $from) -}}
{{- $headers := list -}}
{{- range splitList "," $value -}}
{{- if trim . -}}
{{- $headers = append $headers . -}}
{{- end -}}
{{- end -}}
{{- if or $e.valueFrom (not $headers) -}}
{{- fail (printf "%s may hold credentials: give it from a secret (telemetry.otlp.headers, valueFrom.secretKeyRef), or as a value whose every header refers to a variable from a secret defined before it (Authorization=Bearer%%20$(OTEL_TOKEN)); never from a config map or as a plain value" $var) -}}
{{- end -}}
{{- range $n, $header := $headers -}}
{{- $key := ternary (regexReplaceAll "=.*$" $header "") (printf "number %d" (add1 $n)) (contains "=" $header) -}}
{{- $headerValue := ternary (regexReplaceAll "^[^=]*=" $header "") $header (contains "=" $header) -}}
{{- $fromSecret := false -}}
{{- $later := "" -}}
{{- range include "osstreams.envRefs" $headerValue | fromJsonArray -}}
{{- if and (hasKey $isSecret .) (get $isSecret .) -}}
{{- $fromSecret = true -}}
{{- else if and (not (hasKey $isSecret .)) (has . $names) -}}
{{- $later = . -}}
{{- end -}}
{{- end -}}
{{- if and (not $fromSecret) $later -}}
{{- fail (printf "%s: the header %s refers to %s, which is defined after it: Kubernetes would leave $(%s) as it is; define %s first" $var $key $later $later $later) -}}
{{- end -}}
{{- if not $fromSecret -}}
{{- fail (printf "%s: the header %s takes its value from no secret: every header of the value must refer to a variable from a secret defined before it (Authorization=Bearer%%20$(OTEL_TOKEN)), or give %s from a secret (telemetry.otlp.headers, valueFrom.secretKeyRef)" $var $key $var) -}}
{{- end -}}
{{- end -}}
{{- end -}}
{{- /* What it is, for those that refer to it. */ -}}
{{- $cred := or (gt (len $credRefs) 0) (and (ne $from "") (or (lt (int $i) $chart) (has $from $protected) (regexMatch "^.+-(api-token|data-tls)-[a-z0-9]{10}$" $from))) -}}
{{- $_ := set $isCred $var $cred -}}
{{- $_ := set $isSecret $var (or $cred (gt (len $secretRefs) 0) (ne $from "")) -}}
{{- end -}}
{{- end -}}

{{/* key=value,key=value of a map of resource attributes, sorted. */}}
{{- define "osstreams.resourceAttributes" -}}
{{- $pairs := list -}}
{{- range $k, $v := . -}}
{{- $pairs = append $pairs (printf "%s=%s" $k (toString $v)) -}}
{{- end -}}
{{- join "," $pairs -}}
{{- end -}}

{{/* The volumes of the controller's telemetry: the collector's CA, a client certificate. */}}
{{- define "osstreams.telemetryVolumes" -}}
{{- $t := .Values.telemetry -}}
{{- with $t.otlp.ca }}
{{- if .configMap }}
- name: telemetry-ca
  configMap:
    name: {{ .configMap }}
    items:
      - key: {{ .key }}
        path: ca.crt
{{- else if .secret }}
- name: telemetry-ca
  secret:
    secretName: {{ .secret }}
    items:
      - key: {{ .key }}
        path: ca.crt
{{- end }}
{{- end }}
{{- with $t.otlp.clientCertificate.secret }}
- name: telemetry-client
  secret:
    secretName: {{ . }}
    items:
      - key: tls.crt
        path: tls.crt
      - key: tls.key
        path: tls.key
{{- end }}
{{- end -}}

{{- define "osstreams.telemetryMounts" -}}
{{- $t := .Values.telemetry -}}
{{- if or $t.otlp.ca.configMap $t.otlp.ca.secret }}
- name: telemetry-ca
  mountPath: /etc/streams/telemetry/ca
  readOnly: true
{{- end }}
{{- if $t.otlp.clientCertificate.secret }}
- name: telemetry-client
  mountPath: /etc/streams/telemetry/client
  readOnly: true
{{- end }}
{{- end -}}
