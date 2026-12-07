{{/*
Copyright (c) 2026-present devtank42 GmbH
SPDX-License-Identifier: AGPL-3.0-only
*/}}

{{- define "qnop.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" }}
{{- end }}

{{- define "qnop.fullname" -}}
{{- if .Values.fullnameOverride }}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- $name := default .Chart.Name .Values.nameOverride }}
{{- if contains $name .Release.Name }}
{{- .Release.Name | trunc 63 | trimSuffix "-" }}
{{- else }}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" }}
{{- end }}
{{- end }}
{{- end }}

{{- define "qnop.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" }}
{{- end }}

{{- define "qnop.selectorLabels" -}}
app.kubernetes.io/name: {{ include "qnop.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end }}

{{- define "qnop.labels" -}}
helm.sh/chart: {{ include "qnop.chart" . }}
{{ include "qnop.selectorLabels" . }}
app.kubernetes.io/version: {{ include "qnop.version" . | trunc 63 | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
app.kubernetes.io/part-of: qnop
{{- end }}

{{/* Selector of the qnop server pods (not the bundled stores). */}}
{{- define "qnop.serverSelectorLabels" -}}
{{ include "qnop.selectorLabels" . }}
app.kubernetes.io/component: server
{{- end }}

{{- define "qnop.serviceAccountName" -}}
{{- if .Values.serviceAccount.create }}
{{- default (include "qnop.fullname" .) .Values.serviceAccount.name }}
{{- else }}
{{- default "default" .Values.serviceAccount.name }}
{{- end }}
{{- end }}

{{/*
The image tag: explicit tag, else the chart's appVersion. A source checkout carries the
placeholder appVersion `0.0.0-source`, which names no published image.
*/}}
{{- define "qnop.version" -}}
{{- default .Chart.AppVersion .Values.image.tag }}
{{- end }}

{{/* The tag to pull: the version, plus the variant's suffix (`-office`, issue #1017). */}}
{{- define "qnop.imageTag" -}}
{{- include "qnop.version" . }}{{ with .Values.image.variant }}-{{ . }}{{ end }}
{{- end }}

{{- define "qnop.image" -}}
{{- if .Values.image.digest }}
{{- printf "%s@%s" .Values.image.repository .Values.image.digest }}
{{- else }}
{{- $tag := include "qnop.imageTag" . }}
{{- if eq (include "qnop.version" .) "0.0.0-source" }}
{{- fail "This chart comes from a source checkout and names no published image. Set image.tag (e.g. --set image.tag=1.3.0) or install the released chart from oci://registry-1.docker.io/qnophq/qnop." }}
{{- end }}
{{- printf "%s:%s" .Values.image.repository $tag }}
{{- end }}
{{- end }}

{{/* repository:tag for the bundled stores; the tag may carry an @sha256 digest. */}}
{{- define "qnop.storeImage" -}}
{{- printf "%s:%s" .repository .tag }}
{{- end }}

{{/* Public URL: explicit, else from the ingress or HTTPRoute host. */}}
{{- define "qnop.publicUrl" -}}
{{- if .Values.publicUrl }}
{{- .Values.publicUrl | trimSuffix "/" }}
{{- else if and .Values.ingress.enabled .Values.ingress.host }}
{{- printf "%s://%s" (ternary "https" "http" .Values.ingress.tls.enabled) .Values.ingress.host }}
{{- else if and .Values.httpRoute.enabled .Values.httpRoute.hostnames }}
{{- printf "https://%s" (first .Values.httpRoute.hostnames) }}
{{- end }}
{{- end }}

{{/* The port Actuator (and so the probes) listens on. */}}
{{- define "qnop.managementPortName" -}}
{{- if .Values.management.port }}management{{ else }}http{{ end }}
{{- end }}

{{/* ---- Secrets ---------------------------------------------------------------------- */}}

{{- define "qnop.authSecretName" -}}
{{- default (printf "%s-auth" (include "qnop.fullname" .)) .Values.auth.existingSecret }}
{{- end }}

{{- define "qnop.dbSecretName" -}}
{{- if .Values.postgresql.enabled }}
{{- default (printf "%s-postgresql" (include "qnop.fullname" .)) .Values.postgresql.existingSecret }}
{{- else if .Values.database.existingSecret }}
{{- .Values.database.existingSecret }}
{{- else }}
{{- printf "%s-database" (include "qnop.fullname" .) }}
{{- end }}
{{- end }}

{{- define "qnop.dbSecretKey" -}}
{{- if or .Values.postgresql.enabled (not .Values.database.existingSecret) }}password{{ else }}{{ .Values.database.passwordKey }}{{ end }}
{{- end }}

{{- define "qnop.s3SecretName" -}}
{{- if .Values.minio.enabled }}
{{- default (printf "%s-minio" (include "qnop.fullname" .)) .Values.minio.existingSecret }}
{{- else if .Values.objectStorage.existingSecret }}
{{- .Values.objectStorage.existingSecret }}
{{- else }}
{{- printf "%s-object-storage" (include "qnop.fullname" .) }}
{{- end }}
{{- end }}

{{- define "qnop.s3AccessKeyKey" -}}
{{- if or .Values.minio.enabled (not .Values.objectStorage.existingSecret) }}access-key{{ else }}{{ .Values.objectStorage.accessKeyKey }}{{ end }}
{{- end }}

{{- define "qnop.s3SecretKeyKey" -}}
{{- if or .Values.minio.enabled (not .Values.objectStorage.existingSecret) }}secret-key{{ else }}{{ .Values.objectStorage.secretKeyKey }}{{ end }}
{{- end }}

{{/*
A value that must survive upgrades: the value given in values.yaml wins (setting it is how an
operator rotates it); else the one already stored in the Secret; else a fresh random one.
`lookup` needs a live cluster: under `helm template` — and so under Argo CD, which renders that
way — or a client-side dry run it sees nothing, and an empty value would be generated anew on
every render. Such installs must name existing Secrets (docs/KUBERNETES.md, "GitOps").
Arguments: dict "ctx" . "secret" name "key" key "value" given "generate" freshValue
*/}}
{{- define "qnop.stableValue" -}}
{{- $existing := lookup "v1" "Secret" .ctx.Release.Namespace .secret }}
{{- if .value }}
{{- .value }}
{{- else if and $existing $existing.data (hasKey $existing.data .key) }}
{{- index $existing.data .key | b64dec }}
{{- else }}
{{- .generate }}
{{- end }}
{{- end }}

{{/* The same rules the server applies at start-up (ADR-0022, issue #927), checked earlier. */}}
{{- define "qnop.checkSecret" -}}
{{- $v := .value | toString }}
{{- if regexMatch "(?i)change_?me|placeholder" $v }}
{{- fail (printf "%s is a placeholder; set a real value or leave it empty to have one generated" .name) }}
{{- end }}
{{- if lt (len $v) 32 }}
{{- fail (printf "%s must be at least 32 characters long" .name) }}
{{- end }}
{{- if lt (len (uniq (splitList "" $v))) 8 }}
{{- fail (printf "%s must contain at least 8 distinct characters" .name) }}
{{- end }}
{{- end }}

{{- define "qnop.checkSalt" -}}
{{- $v := .value | toString }}
{{- if not (regexMatch "^[0-9a-fA-F]{16,}$" $v) }}
{{- fail (printf "%s must be hex-encoded and at least 16 digits long (e.g. `openssl rand -hex 32`)" .name) }}
{{- end }}
{{- end }}

{{/* ---- Checks that refuse a configuration the server would refuse later ---------------- */}}

{{- define "qnop.validate" -}}
{{- if and (or (gt (int .Values.replicaCount) 1) .Values.autoscaling.enabled) (not .Values.multiInstance.acknowledged) }}
{{- fail "More than one qnop replica is not yet supported: some items of https://github.com/qnophq/qnop/issues/891 are still open (a safe concurrent first start, the job-queue lease, rolling-update compatibility). Set multiInstance.acknowledged=true to run several replicas anyway." }}
{{- end }}
{{- if and .Values.ingress.enabled (not .Values.ingress.host) }}
{{- fail "ingress.host is required while the ingress is enabled (e.g. --set ingress.host=qnop.example.com), or set ingress.enabled=false" }}
{{- end }}
{{- if and .Values.ingress.enabled .Values.httpRoute.enabled }}
{{- fail "Enable either ingress or httpRoute, not both" }}
{{- end }}
{{- if and .Values.httpRoute.enabled (not .Values.httpRoute.parentRefs) }}
{{- fail "httpRoute.parentRefs is required while the HTTPRoute is enabled" }}
{{- end }}
{{- if not .Values.postgresql.enabled }}
{{- if not .Values.database.host }}
{{- fail "database.host is required when the bundled PostgreSQL is disabled (postgresql.enabled=false)" }}
{{- end }}
{{- if and (not .Values.database.existingSecret) (not .Values.database.password) }}
{{- fail "Set database.existingSecret (recommended) or database.password for the external PostgreSQL" }}
{{- end }}
{{- if and .Values.database.password (has .Values.database.password (list "qnop" "postgres" "password")) }}
{{- fail "database.password is a well-known default; the server refuses it (issue #922)" }}
{{- end }}
{{- end }}
{{- if not .Values.minio.enabled }}
{{- if and (not .Values.objectStorage.existingSecret) (or (not .Values.objectStorage.accessKey) (not .Values.objectStorage.secretKey)) }}
{{- fail "Set objectStorage.existingSecret (recommended) or objectStorage.accessKey and objectStorage.secretKey for the external object store" }}
{{- end }}
{{- if and .Values.objectStorage.secretKey (has .Values.objectStorage.secretKey (list "qnop_secret" "minioadmin")) }}
{{- fail "objectStorage.secretKey is a well-known default; the server refuses it (issue #922)" }}
{{- end }}
{{- end }}
{{- if not (has .Values.auth.secretsWriteFormat (list "v2" "legacy")) }}
{{- fail "auth.secretsWriteFormat must be v2 or legacy" }}
{{- end }}
{{- if and .Values.metrics.serviceMonitor.enabled (not .Values.management.port) (not .Values.metrics.scrapeTokenSecret) }}
{{- fail "metrics.serviceMonitor needs management.port (preferred) or metrics.scrapeTokenSecret: without either, the scrape needs an admin token" }}
{{- end }}
{{- if and .Values.management.port (eq (int .Values.management.port) 8080) }}
{{- fail "management.port must differ from the application port 8080" }}
{{- end }}
{{- end }}
