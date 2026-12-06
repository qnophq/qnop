# ADR-0066: Kubernetes packaging via a Helm chart

- **Status:** Accepted
- **Date:** 2026-12-06
- **Deciders:** devtank42 (with Claude)

## Context

qnop shipped as a container image plus Docker Compose stacks (ADR-0040, `deploy/`). There was no
Kubernetes manifest, so every operator on Kubernetes wrote their own — and the details that decide
whether qnop runs well there are not obvious from the outside: which health endpoint a probe may
use, that the three auth secrets must never change once data exists, that ingress-nginx's 1 MB body
limit silently breaks every upload, that the image's user is a name the kubelet cannot check.

Issue #892 asks for one command that yields a working evaluation instance, and for the same chart to
carry a production install against an external PostgreSQL and S3. Running more than one replica is
not yet safe (issue #891), so the chart has to prepare for scaling without allowing it by accident.

## Decision

### Shape and location

A plain Helm chart (no library chart, no subcharts) at `deploy/helm/qnop/`, with
`values.schema.json`, `helm-unittest` suites under `tests/` and an example production values file.
`values.yaml` mirrors the environment contract of `docs/DEPLOYMENT.md`; anything not modelled
passes through `extraEnv`.

### Versioning and distribution

- The chart is versioned **in lockstep with qnop**. The repository copy carries the placeholder
  `0.0.0-source` for both `version` and `appVersion`; `release.yml` stamps both from the release tag
  when it packages the chart. A chart fixed between releases ships with the next release.
- A source checkout therefore names no published image. The chart **refuses to render** without an
  explicit `image.tag` (or digest) rather than pull a tag that does not exist.
- The packaged chart is pushed as an **OCI artifact** to Docker Hub (`oci://registry-1.docker.io/qnophq/qnop`, next to
  the image `qnophq/qnop-ce`; the repository must carry the chart's name) and to GHCR
  (`oci://ghcr.io/qnophq/charts/qnop`), each signed
  keyless with cosign under the release workflow's identity like the image, and attached to the
  GitHub release. The Artifact Hub listing is a one-time maintainer step (`deploy/helm/artifacthub-repo.yml`).
- Renovate's `helm-values` manager keeps the image digests in `values.yaml` current, except
  PostgreSQL major versions, which need `pg_upgrade`.

### Bundled dependencies

For evaluation, the chart brings its **own minimal StatefulSets**: the official `postgres:18` image
and the Chainguard MinIO image the compose stacks already use (#831), each with a PVC, enabled by
default and labelled "evaluation only". qnop creates the bucket itself (`QNOP_S3_AUTO_CREATE_BUCKET`).
**No Bitnami subcharts**: their free images and charts are no longer reliably available, and a
subchart's own values surface would become part of qnop's. Production disables both and points
`database.*` and `objectStorage.*` at a managed or operator-run store (`examples/values-production.yaml`).

### Secrets

- `QNOP_AUTH_JWT_SECRET`, `QNOP_AUTH_ENCRYPTION_KEY`, `QNOP_AUTH_ENCRYPTION_SALT` come from an
  `existingSecret`, from explicit values (which win, so setting one is how it is rotated), or the
  chart generates them **once** and reads them back with `lookup` on every upgrade. The bundled
  stores' passwords work the same way and can also come from an `existingSecret`.
- `lookup` needs a live cluster. Renderers that use `helm template` — Argo CD among them — see
  nothing and would regenerate the values on every sync, so such installs must name existing
  Secrets for all of them (`docs/KUBERNETES.md`, "GitOps"). The chart cannot detect this case.
- Generated Secrets carry `helm.sh/resource-policy: keep`. The PVCs of the StatefulSets already
  survive `helm uninstall`; a reinstall onto them must find the same keys, or the database password
  and every stored secret become unreadable.
- The chart applies the server's own start-up rules early (ADR-0022, #922, #927): no placeholders,
  at least 32 characters and 8 distinct characters, a hex salt, no well-known store passwords.

### Workload

- **One replica.** `replicaCount > 1` or an enabled autoscaler fails the render until
  `multiInstance.acknowledged=true` — an explicit statement that #891's limits are understood. The
  PDB, HPA, rolling strategy and probes are already in place for when #891 lands.
- `RollingUpdate` with `maxSurge: 1, maxUnavailable: 0`; the Liquibase lock serialises the migration
  while old and new pod overlap.
- **Probes** use the liveness and readiness groups, never the aggregate `/actuator/health`, which
  also reports cluster-wide state (a stuck job) and would restart or unready every pod at once
  (ADR-0037, #891 §4.1). They follow the management port when one is set.
- **Graceful shutdown:** a `preStop` pause so the endpoint leaves the Service first, and a
  termination grace period above `QNOP_HTTP_SHUTDOWN_GRACE` plus that pause.
- **Restricted Pod Security Standard** for every pod the chart creates: non-root with a *numeric*
  UID (the image's `USER qnop` is a name, which the kubelet cannot verify for `runAsNonRoot`), no
  privilege escalation, all capabilities dropped, `RuntimeDefault` seccomp, read-only root
  filesystem with an `emptyDir` on `/tmp`. An init container waits for PostgreSQL and the object
  store, so a first install does not crash-loop while they start.

### Networking

A `ClusterIP` Service without session affinity, and either an Ingress or a Gateway API `HTTPRoute`.
The Ingress always carries `nginx.ingress.kubernetes.io/proxy-body-size` sized from
`QNOP_UPLOAD_MULTIPART_LIMIT_MB`; other controllers ignore it, and an operator's own value wins.
`QNOP_HTTP_FORWARD_HEADERS_STRATEGY` defaults to `framework`, since the pods are only reachable
through the ingress. `QNOP_AUTH_RATELIMIT_TRUSTEDPROXYCIDRS` is **not** guessed: a default broad
enough to cover every cluster's pod network would also cover many intranets' client ranges and let
clients choose their own address. `NOTES.txt` warns while it is empty. NetworkPolicies are optional;
egress restriction is a separate opt-in because SMTP and OIDC destinations are deployment-specific.

### DOCX

The released image has no LibreOffice (`deploy/Dockerfile`), so the chart's default install accepts
PDF only and says so in `NOTES.txt`. Publishing an image variant with LibreOffice is a release
pipeline change of its own and is tracked in #1017; until then `image.repository` selects any image
that has it.

### Quality gates

`scripts/helm-check.sh` (lint `--strict` on every values file, `helm-unittest`, `kubeconform -strict`
including the CRD-backed kinds) and `scripts/helm-e2e.sh` on kind. The end-to-end run installs the
last release into a namespace that enforces the restricted standard, reviews a PDF, upgrades to the
branch image (which must keep the generated secrets and data and accept a DOCX), then uninstalls and
reinstalls onto the kept volumes. `.github/workflows/helm.yml` runs both on chart changes and weekly.

## Consequences

- One documented install path for Kubernetes, tested against a real cluster on every chart change.
- A chart-only fix waits for the next qnop release. Acceptable while chart and server change together.
- The chart repository on GHCR must be public for an anonymous `helm install`; a maintainer sets the
  package visibility once after the first release that pushes it.
- The evaluation stores are deliberately thin: no replication, no backups, no tuning. Anyone who
  outgrows them moves to `examples/values-production.yaml`, not to more knobs on the bundled pods.
- Scaling out remains blocked on #891; the chart gate is the single place to lift.

## Alternatives considered

- **Plain manifests or Kustomize.** No templating of the many environment variables and no install
  lifecycle (generated secrets, tests, upgrades). Rejected; the chart can still be rendered to
  manifests with `helm template`, provided every secret comes from an existing Secret.
- **Bitnami PostgreSQL/MinIO subcharts.** See above: availability and a foreign values surface.
- **An operator with CRDs.** Out of proportion for one stateless Deployment; enterprise packaging
  (ADR-0039) can layer on this chart with an image override and extra values.
- **An independent chart version.** Decouples chart fixes from releases, but every chart release
  then needs its own bump and changelog, and `appVersion` still has to follow the image. Lockstep is
  simpler until there is a real need.
- **Migrations as a separate Job.** Useful for restricted database roles (docs/DEPLOYMENT.md, "Audit-trail
  integrity") and for #891; not needed for a single replica. Left for the multi-instance work.
