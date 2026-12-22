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

{{/*
The TLS secret of the REST APIs and the bundle repository (keys tls.crt,
tls.key and ca.crt): the user's, cert-manager's or the chart's.
*/}}
{{- define "osstreams.tlsSecretName" -}}
{{- default (printf "%s-tls" (include "osstreams.fullname" .)) .Values.tls.existingSecret -}}
{{- end -}}

{{/* The secret of the chart's own CA: its certificate and key, which no pod mounts. */}}
{{- define "osstreams.tlsCASecretName" -}}
{{- printf "%s-tls-ca" (include "osstreams.fullname" .) -}}
{{- end -}}

{{/*
The DNS names of the server certificate, one per line: what the clients
dial. The processing elements and the controller reach the controller's API
and the bundle repository as streams-api.<namespace>; the processing
elements reach the API of a job's consistent region operator as
streams-<job>-consistentregion-api.<namespace>.svc, which the wildcard
covers (a wildcard is one label: it covers no other name of the list).
*/}}
{{- define "osstreams.tlsDnsNames" -}}
{{- $ns := .Release.Namespace -}}
{{- $domain := .Values.tls.clusterDomain -}}
streams-api
streams-api.{{ $ns }}
streams-api.{{ $ns }}.svc
streams-api.{{ $ns }}.svc.{{ $domain }}
*.{{ $ns }}.svc
*.{{ $ns }}.svc.{{ $domain }}
{{- end -}}
