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
