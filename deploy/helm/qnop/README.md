<!-- SPDX-License-Identifier: AGPL-3.0-only -->
<!-- Generated from values.yaml by helm-docs (README.md.gotmpl); edit those, not README.md. -->
# qnop Helm chart

qnop (Qualified Notes on Papers) — document review for PDF and DOCX, Community edition. One container serves the REST API and the web UI; PostgreSQL and S3-compatible object storage hold the state.

```bash
helm install qnop oci://registry-1.docker.io/qnophq/qnop \
  --namespace qnop --create-namespace \
  --set ingress.host=qnop.example.com
```

The defaults give an **evaluation** install: bundled PostgreSQL and MinIO, generated secrets,
one replica. For production start from [`examples/values-production.yaml`](examples/values-production.yaml).
The guide is [docs/KUBERNETES.md](../../../docs/KUBERNETES.md); the environment contract every value
maps onto is [docs/DEPLOYMENT.md](../../../docs/DEPLOYMENT.md).

## Requirements

Kubernetes: `>=1.29.0-0`

## Values

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| admin.existingSecret | string | `""` | Name of a Secret holding the initial `admin` password under `password`. Recommended for automated installs; without it a one-time password is generated on first start and shown in the pod's log (see NOTES). |
| admin.passwordKey | string | `"password"` | Key in that Secret. |
| affinity | object | `{}` |  |
| auth.encryptionKey | string | `""` | Key material for stored secrets (>= 32 characters, >= 8 distinct). Empty = generated once and kept; a value set here replaces the stored one — rotate only as docs/DEPLOYMENT.md describes, with the old key in `previousEncryptionSecret`. |
| auth.encryptionSalt | string | `""` | Hex-encoded salt (>= 16 hex digits). Empty = generated. |
| auth.existingSecret | string | `""` | Name of an existing Secret with the keys `jwt-secret`, `encryption-key` and `encryption-salt` (the salt hex-encoded). When empty, the chart creates one: from the values below if set, otherwise generated once at install and kept across upgrades. ROTATING the encryption key or salt makes stored secrets (SMTP password, OIDC client secrets) unreadable — follow docs/DEPLOYMENT.md, "Rotating the encryption key". |
| auth.jwtSecret | string | `""` | HMAC secret for access tokens (>= 32 characters, >= 8 distinct). Empty = generated once and kept; a value set here replaces the stored one (changing it ends all sessions). |
| auth.previousEncryptionSecret | string | `""` | Name of a Secret with `encryption-key-previous` (and optionally `encryption-salt-previous`), only while rotating the encryption key. |
| auth.rateLimitStore | string | `""` | Where rate-limit buckets live (QNOP_AUTH_RATELIMIT_STORE): `memory` or `database`. Empty picks `database` whenever more than one replica can run (replicaCount > 1 or the autoscaler), so the configured limits hold across replicas instead of once per replica (issue #672). |
| auth.secretsWriteFormat | string | `"v2"` | `v2` (default) or `legacy`; see docs/DEPLOYMENT.md before changing. |
| auth.trustedProxyCidrs | string | `""` | Comma-separated CIDRs of every proxy hop in front of qnop (the ingress controller's pods, the load balancer). Only then are rate limits and usage tracking keyed on the real client address. Never list a range clients connect from (docs/DEPLOYMENT.md). |
| autoscaling.enabled | bool | `false` | Needs `multiInstance.acknowledged=true`. |
| autoscaling.maxReplicas | int | `4` |  |
| autoscaling.minReplicas | int | `2` |  |
| autoscaling.targetCPUUtilizationPercentage | int | `75` |  |
| database.existingSecret | string | `""` | Existing Secret with the database password. |
| database.host | string | `""` | External PostgreSQL host (14 or newer). Ignored while `postgresql.enabled=true`. |
| database.name | string | `"qnop"` |  |
| database.password | string | `""` | Password; prefer `existingSecret` in production. |
| database.passwordKey | string | `"password"` | Key in that Secret. |
| database.port | int | `5432` |  |
| database.username | string | `"qnop"` |  |
| extraEnv | list | `[]` | Extra environment variables for the qnop container (any of docs/DEPLOYMENT.md). |
| extraEnvFrom | list | `[]` | Extra `envFrom` sources. |
| extraVolumeMounts | list | `[]` |  |
| extraVolumes | list | `[]` | Extra volumes and mounts for the qnop pod. |
| features | object | `{}` | Feature switches, rendered as QNOP_FEATURES_<NAME>, e.g. `selfRegistration: false` becomes QNOP_FEATURES_SELF_REGISTRATION=false. See docs/DEPLOYMENT.md for the list. |
| fullnameOverride | string | `""` | Overrides the full resource name prefix (default: `<release>-qnop`). |
| http.corsAllowedOrigins | string | `""` | Only needed for a browser client on a different origin; the embedded UI is same-origin. |
| http.forwardHeadersStrategy | string | `"framework"` | `framework` lets X-Forwarded-Proto/Host from the ingress drive scheme and host (Secure cookies, redirects). Set `none` only if clients reach the pods directly. Avoid `native`: Tomcat then trusts its own proxy list, not `auth.trustedProxyCidrs` (#1021). |
| http.shutdownGraceSeconds | int | `30` | Graceful-shutdown drain window (QNOP_HTTP_SHUTDOWN_GRACE, seconds). |
| http.uploadLimitMb | int | `55` | Multipart ceiling in MB (QNOP_UPLOAD_MULTIPART_LIMIT_MB). Also sizes the ingress body limit, so uploads up to this size pass the ingress. |
| httpRoute | object | `{"annotations":{},"enabled":false,"hostnames":[],"parentRefs":[]}` | Gateway API HTTPRoute as an alternative to the Ingress. |
| httpRoute.parentRefs | list | `[]` | e.g. `[{name: shared-gateway, namespace: gateway-system}]` |
| image.digest | string | `""` | Pins the image by digest (`sha256:…`); takes precedence over the tag. |
| image.pullPolicy | string | `"IfNotPresent"` |  |
| image.repository | string | `"docker.io/qnophq/qnop-ce"` | The released image (ADR-0040). |
| image.tag | string | `""` | Defaults to the chart's appVersion. Required when installing from a source checkout. |
| image.variant | string | `""` | `office` selects the image variant with headless LibreOffice (tag suffix `-office`, issue #1017, published since 1.4.0): DOCX ingest and the PDF annotation export work. Empty = the plain image, which accepts PDF only. Size the memory limit for `office.maxConcurrent` conversions and read docs/DEPLOYMENT.md, "Office converter isolation". Ignored when `digest` is set. |
| imagePullSecrets | list | `[]` | Secrets for pulling the image from a private registry, e.g. `[{name: regcred}]`. |
| ingress.annotations | object | `{}` | Extra annotations. The chart adds `nginx.ingress.kubernetes.io/proxy-body-size` sized from `http.uploadLimitMb` unless you set it here. |
| ingress.className | string | `""` | Ingress class, e.g. `nginx`, `traefik`. Empty uses the cluster default. |
| ingress.clusterIssuer | string | `""` | cert-manager ClusterIssuer; adds the `cert-manager.io/cluster-issuer` annotation. |
| ingress.enabled | bool | `true` |  |
| ingress.host | string | `""` | Host name. Required while the ingress is enabled. |
| ingress.tls.enabled | bool | `false` | Serve TLS. The refresh cookie is `Secure`, so logins over plain HTTP only work for local evaluation. |
| ingress.tls.secretName | string | `""` | Secret with the certificate (created by cert-manager when `clusterIssuer` is set). |
| initContainers | list | `[]` | Extra init containers and sidecars. |
| jvm.extraOpts | string | `""` | Extra JVM flags (JAVA_TOOL_OPTIONS). The image sets MaxRAMPercentage=75 and ExitOnOutOfMemoryError on its command line, which wins over a percentage here: cap the heap with `-Xmx`, e.g. `-Xmx1536m` to leave room for LibreOffice in the office variant. |
| limits | object | `{}` | Instance quotas, rendered as QNOP_LIMITS_<NAME>, e.g. `maxUsers: 50` (0 = unlimited). |
| logging.format | string | `""` | Empty for plain text, `ecs`, `gelf` or `logstash` for structured JSON (QNOP_LOG_FORMAT). |
| logging.level | string | `"INFO"` | Level of qnop's own loggers (QNOP_LOG_LEVEL_QNOP). |
| management.port | string | `""` | Serve Actuator (health, metrics) on its own port, e.g. 8081. The probes follow it. The port is never exposed through the ingress; scrapes arriving there need no token. |
| metrics.scrapeTokenSecret | string | `""` | Existing Secret with a scrape token (key `token`, >= 32 characters) for Prometheus when no management port is set (QNOP_METRICS_SCRAPE_TOKEN). |
| metrics.serviceMonitor.enabled | bool | `false` | Create a Prometheus Operator ServiceMonitor. Needs `management.port` or `metrics.scrapeTokenSecret`. |
| metrics.serviceMonitor.interval | string | `"30s"` |  |
| metrics.serviceMonitor.labels | object | `{}` |  |
| minio | object | one MinIO pod; the individual settings are listed below | EVALUATION ONLY: a single MinIO pod with a PersistentVolumeClaim. Use a managed S3 or an operator-run store in production and set `objectStorage.*`. |
| minio.enabled | bool | `true` | Deploy the bundled MinIO pod. |
| minio.existingSecret | string | `""` | Existing Secret with the bundled MinIO's root credentials (keys `access-key`, `secret-key`). Empty = generated once and kept. Required under `helm template` renderers. |
| minio.image.pullPolicy | string | `"IfNotPresent"` | Image pull policy. |
| minio.image.repository | string | `"cgr.dev/chainguard/minio"` | MinIO image repository. |
| minio.image.tag | string | `latest@sha256:…` (see `values.yaml`) | MinIO image tag, pinned by digest and kept current by Renovate. |
| minio.persistence.size | string | `"20Gi"` | Size of the MinIO PersistentVolumeClaim. |
| minio.persistence.storageClass | string | `""` | StorageClass of the PersistentVolumeClaim; empty uses the cluster default. |
| minio.resources | object | `{"limits":{"memory":"1Gi"},"requests":{"cpu":"100m","memory":"256Mi"}}` | Resource requests and limits of the MinIO container. |
| multiInstance.acknowledged | bool | `false` | Running more than one replica is not yet supported: some items of issue #891 — a safe concurrent first start, the job-queue lease, rolling-update compatibility — are still open. The chart refuses `replicaCount > 1` or an enabled autoscaler until you set this to true, stating that you have read #891 and accept those limits. |
| nameOverride | string | `""` | Overrides the chart name in resource names. |
| networkPolicy.egress.extraTo | list | `[]` |  |
| networkPolicy.egress.restrict | bool | `false` | When true, qnop may only reach DNS, the bundled stores and `extraTo`. List your external PostgreSQL, S3, SMTP and OIDC provider there, or keep this false. |
| networkPolicy.enabled | bool | `false` | Restrict traffic to and from the qnop pods (and the bundled stores). |
| networkPolicy.ingressFrom | list | `[{"namespaceSelector":{"matchLabels":{"kubernetes.io/metadata.name":"ingress-nginx"}}}]` | Who may reach qnop's HTTP port, as NetworkPolicy peers. Default: the namespace of an ingress-nginx controller. Adjust to your controller. |
| networkPolicy.managementFrom | list | `[]` | Who may reach the management port, i.e. Prometheus, e.g. its namespace. Empty admits only the `helm test` pod, so a ServiceMonitor scrape would be dropped. (The kubelet's probes are not subject to NetworkPolicy.) |
| nodeSelector | object | `{}` |  |
| objectStorage.accessKey | string | `""` |  |
| objectStorage.accessKeyKey | string | `"access-key"` |  |
| objectStorage.autoCreateBucket | bool | `false` | Create the bucket on first start (always on for the bundled MinIO). |
| objectStorage.bucket | string | `"qnop-documents"` |  |
| objectStorage.endpoint | string | `""` | S3 endpoint. Empty means AWS S3. Ignored while `minio.enabled=true`. |
| objectStorage.existingSecret | string | `""` | Existing Secret with the S3 credentials. |
| objectStorage.pathStyleAccess | bool | `true` | `true` for MinIO and most self-hosted stores, `false` for AWS S3. |
| objectStorage.region | string | `"us-east-1"` |  |
| objectStorage.secretKey | string | `""` |  |
| objectStorage.secretKeyKey | string | `"secret-key"` |  |
| office.maxConcurrent | int | `2` | Conversions running at once, per pod (ADR-0055). Only matters with an image that has LibreOffice; size the memory limit for it. |
| office.timeout | string | `"60s"` | Per-conversion timeout (QNOP_OFFICE_TIMEOUT). |
| podAnnotations | object | `{}` |  |
| podDisruptionBudget.enabled | bool | `false` | With a single replica a PDB with minAvailable would block node drains; the default allows one pod to be evicted. |
| podDisruptionBudget.maxUnavailable | int | `1` |  |
| podLabels | object | `{}` |  |
| podSecurityContext.fsGroup | int | `999` |  |
| podSecurityContext.runAsGroup | int | `999` |  |
| podSecurityContext.runAsNonRoot | bool | `true` |  |
| podSecurityContext.runAsUser | int | `999` | The image's `qnop` user. |
| podSecurityContext.seccompProfile.type | string | `"RuntimeDefault"` |  |
| postgresql | object | one PostgreSQL pod; the individual settings are listed below | EVALUATION ONLY: a single PostgreSQL pod with a PersistentVolumeClaim. Use a managed or operator-run PostgreSQL (e.g. CloudNativePG) in production and set `database.*`. |
| postgresql.enabled | bool | `true` | Deploy the bundled PostgreSQL pod. |
| postgresql.existingSecret | string | `""` | Existing Secret with the bundled database's password (key `password`). Empty = generated once and kept. Required under Argo CD and other `helm template` renderers. |
| postgresql.image.pullPolicy | string | `"IfNotPresent"` | Image pull policy. |
| postgresql.image.repository | string | `"docker.io/library/postgres"` | PostgreSQL image repository. |
| postgresql.image.tag | string | `18@sha256:…` (see `values.yaml`) | PostgreSQL image tag, pinned by digest and kept current by Renovate. |
| postgresql.persistence.size | string | `"8Gi"` | Size of the PostgreSQL PersistentVolumeClaim. |
| postgresql.persistence.storageClass | string | `""` | StorageClass of the PersistentVolumeClaim; empty uses the cluster default. |
| postgresql.resources | object | `{"limits":{"memory":"1Gi"},"requests":{"cpu":"100m","memory":"256Mi"}}` | Resource requests and limits of the PostgreSQL container. |
| preStopSleepSeconds | int | `10` | Seconds the pod sleeps in preStop so the endpoint is removed from the Service before Tomcat stops accepting connections. |
| priorityClassName | string | `""` |  |
| probes.liveness.failureThreshold | int | `4` |  |
| probes.liveness.periodSeconds | int | `15` |  |
| probes.liveness.timeoutSeconds | int | `5` |  |
| probes.readiness.failureThreshold | int | `3` |  |
| probes.readiness.periodSeconds | int | `5` |  |
| probes.readiness.timeoutSeconds | int | `3` |  |
| probes.startup | object | `{"failureThreshold":60,"periodSeconds":10,"timeoutSeconds":5}` | Allows this long for the first start, including the Liquibase migration. |
| publicUrl | string | `""` | Public URL of the instance, e.g. `https://qnop.example.com`. Derived from the ingress or HTTPRoute host when empty. Used as the OIDC login's redirect base. |
| replicaCount | int | `1` | Replicas. More than one needs `multiInstance.acknowledged=true` (see below). |
| resources.limits.memory | string | `"2Gi"` |  |
| resources.requests.cpu | string | `"250m"` |  |
| resources.requests.memory | string | `"1Gi"` |  |
| securityContext.allowPrivilegeEscalation | bool | `false` |  |
| securityContext.capabilities.drop[0] | string | `"ALL"` |  |
| securityContext.readOnlyRootFilesystem | bool | `true` |  |
| service.annotations | object | `{}` |  |
| service.port | int | `8080` |  |
| service.type | string | `"ClusterIP"` |  |
| serviceAccount.annotations | object | `{}` |  |
| serviceAccount.automount | bool | `false` | qnop never talks to the Kubernetes API. |
| serviceAccount.create | bool | `true` |  |
| serviceAccount.name | string | `""` |  |
| sidecars | list | `[]` |  |
| strategy | object | `{"rollingUpdate":{"maxSurge":1,"maxUnavailable":0},"type":"RollingUpdate"}` | Rolling update that never drops below the desired replica count. The Liquibase lock serialises the migration when the new pod starts next to the old one. |
| tests.image | string | `""` | Image for the `helm test` pod; empty uses the qnop image (it has curl). |
| tmpVolume | object | `{"sizeLimit":"2Gi"}` | Size of the writable /tmp (uploads are spooled there, PDF rendering, the generated admin password file). The root filesystem is read-only. |
| tolerations | list | `[]` |  |
| topologySpreadConstraints | list | `[]` |  |
| waitForDependencies | bool | `true` | Start qnop only once PostgreSQL and the object store accept TCP connections, instead of letting it crash-loop while they come up. |
