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

What the chart checks of it, and no more:
 - the OTLP headers of the chart's own values come from a secret (telemetry.otlp.headers.secret
   is the only way to give them: there is no value for a literal);
 - telemetry.otlp.endpoint, telemetry.traces.samplerArg and telemetry.resourceAttributes hold no
   $(NAME) reference: Kubernetes would expand it, to a credential of the controller perhaps, in a
   URL or a value that is exported. The schema refuses any $ there, and the template refuses the
   reference itself, since the schema's validation can be skipped (helm --skip-schema-validation,
   and the like in Flux and Argo CD);
 - the endpoint has no user information, query or fragment (the schema);
 - OTLP over HTTP only (the schema: the controller has no gRPC sender);
 - telemetry.extraEnv repeats no variable that the chart sets (below).
What telemetry.extraEnv and controller.extraEnv hold otherwise is the administrator's: the chart
renders it as it is.
*/}}
{{- define "osstreams.telemetryEnv" -}}
{{- $t := .Values.telemetry -}}
{{- if not $t.otlp.endpoint -}}
{{- fail "telemetry.enabled: set telemetry.otlp.endpoint, the collector's OTLP/HTTP endpoint" -}}
{{- end -}}
{{- if and $t.otlp.ca.configMap $t.otlp.ca.secret -}}
{{- fail "telemetry.otlp.ca: set configMap or secret, not both" -}}
{{- end -}}
{{- if contains "$(" (toString $t.otlp.endpoint) -}}
{{- fail "telemetry.otlp.endpoint: no $(NAME) reference: Kubernetes would put that variable of the controller in the URL" -}}
{{- end -}}
{{- if contains "$(" (toString (default "" $t.traces.samplerArg)) -}}
{{- fail "telemetry.traces.samplerArg: no $(NAME) reference: Kubernetes would put that variable of the controller there" -}}
{{- end -}}
{{- range $name, $value := $t.resourceAttributes -}}
{{- if contains "$(" (printf "%s=%s" $name (toString $value)) -}}
{{- fail (printf "telemetry.resourceAttributes.%s: no $(NAME) reference: Kubernetes would put that variable of the controller in the attribute" $name) -}}
{{- end -}}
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
The controller's own variables (the telemetry's, the JVM's options and controller.extraEnv follow
them in the Deployment).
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
