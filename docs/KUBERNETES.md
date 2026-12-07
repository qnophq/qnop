# Running qnop on Kubernetes

qnop ships a Helm chart (`oci://registry-1.docker.io/qnophq/qnop` on Docker Hub, mirrored to `oci://ghcr.io/qnophq/charts/qnop`; source in [`deploy/helm/qnop`](../deploy/helm/qnop); ADR-0066). It needs Kubernetes 1.29 or newer and Helm 3.8 or newer for OCI charts; CI tests it with Helm 4.3, and Helm 3.19 renders the same objects. Everything the chart sets is part of the environment contract in [DEPLOYMENT.md](DEPLOYMENT.md), which stays authoritative; this guide covers what is specific to Kubernetes.

The chart is versioned with qnop: chart `1.4.0` installs qnop `1.4.0`.

## Quick start (evaluation)

```bash
helm install qnop oci://registry-1.docker.io/qnophq/qnop \
  --namespace qnop --create-namespace \
  --set ingress.host=qnop.example.com
```

This gives a working instance with:

- a bundled PostgreSQL and MinIO, each a single pod with a PersistentVolumeClaim — **evaluation only**, no replication, no backups;
- the JWT and encryption keys and the store passwords generated once and kept across upgrades;
- an Ingress for `qnop.example.com` on the cluster's default ingress class, sized for document uploads;
- one replica.

Without an ingress controller, use `--set ingress.enabled=false` and a port-forward:

```bash
kubectl -n qnop port-forward service/qnop 8080:8080   # then open http://localhost:8080
```

The release notes (`helm get notes qnop -n qnop`) repeat how to log in and what to watch out for.

To install from a source checkout instead, name a released image, since the repository copy of the chart carries no version: `helm install qnop deploy/helm/qnop --set image.tag=1.3.0 …`.

## First login

The chart creates the user `admin` on the first start.

- **Recommended for automated installs:** put the password in a Secret and name it, so you know it in advance. It must meet the strength rule in [DEPLOYMENT.md](DEPLOYMENT.md#first-login), or the server stops at start-up.

  ```bash
  kubectl -n qnop create secret generic qnop-admin --from-literal=password='…'
  helm install … --set admin.existingSecret=qnop-admin
  ```

- **Otherwise** a one-time password is generated and printed to the log of the pod that created the admin. With one replica that is the pod; with several starting at once, exactly one of them creates it, and the others log that another instance did — so for multi-replica installs use `admin.existingSecret`. Log in and change it.

  ```bash
  kubectl -n qnop logs -l app.kubernetes.io/component=server --prefix --tail=-1 | grep -A3 'qnop initial admin'
  ```

## Production install

Start from [`examples/values-production.yaml`](../deploy/helm/qnop/examples/values-production.yaml). It disables the bundled stores, reads every secret from a Secret you manage, enables TLS through cert-manager, JSON logs, a management port with a ServiceMonitor (this needs the Prometheus Operator's CRDs; without them `helm install` fails with `no matches for kind "ServiceMonitor"` — set `metrics.serviceMonitor.enabled=false` then), a PodDisruptionBudget and a NetworkPolicy.

1. **PostgreSQL 14 or newer**, managed or operator-run (for example CloudNativePG). Set `database.host`, `database.name`, `database.username` and `database.existingSecret` (key `password`).
2. **S3-compatible object storage.** Set `objectStorage.endpoint` (empty for AWS S3), `region`, `bucket`, `pathStyleAccess` (`false` for AWS S3, `true` for most others) and `objectStorage.existingSecret` (keys `access-key`, `secret-key`). Create the bucket beforehand, or set `objectStorage.autoCreateBucket=true`.
3. **Auth secrets.** Create them once and never lose them:

   ```bash
   kubectl -n qnop create secret generic qnop-auth \
     --from-literal=jwt-secret="$(openssl rand -base64 48)" \
     --from-literal=encryption-key="$(openssl rand -base64 48)" \
     --from-literal=encryption-salt="$(openssl rand -hex 32)"
   ```

   Rotating the encryption key or salt without the procedure in [DEPLOYMENT.md](DEPLOYMENT.md#rotating-the-encryption-key) makes every stored secret (SMTP password, OIDC client secrets) unreadable. For that procedure, `auth.previousEncryptionSecret` names a Secret with `encryption-key-previous` (and optionally `encryption-salt-previous`).
4. **Client addresses.** Set `auth.trustedProxyCidrs` to the pod network of your ingress controller (every proxy hop in front of qnop, nothing clients connect from). Left empty, every client appears to come from the controller and they share one login rate limit. See [Behind a reverse proxy](DEPLOYMENT.md#behind-a-reverse-proxy).

```bash
helm install qnop oci://registry-1.docker.io/qnophq/qnop -n qnop -f values-production.yaml
```

The chart refuses a configuration the server would refuse later: a missing database host or credentials, placeholder or short secrets, a non-hex salt, a well-known store password.

## TLS

The refresh cookie is `Secure`, so a browser keeps a session only over HTTPS. With cert-manager:

```yaml
ingress:
  className: nginx
  host: qnop.example.com
  clusterIssuer: letsencrypt   # adds cert-manager.io/cluster-issuer
  tls:
    enabled: true
    secretName: qnop-tls
```

The chart sets `QNOP_HTTP_FORWARD_HEADERS_STRATEGY=framework` and derives the OIDC redirect base (`QNOP_AUTH_OIDC_FRONTEND_BASE_URL`) from the host; set `publicUrl` if the public URL differs.

**Uploads through the ingress.** ingress-nginx refuses request bodies over 1 MB by default. The chart adds `nginx.ingress.kubernetes.io/proxy-body-size` sized from `http.uploadLimitMb` (55 MB), which covers the largest upload the server accepts. Other controllers ignore the annotation; check their own body limit. Do not let the proxy cache or rewrite `index.html` (see [DEPLOYMENT.md](DEPLOYMENT.md#behind-a-reverse-proxy)).

**Gateway API.** Instead of the Ingress: `ingress.enabled=false`, `httpRoute.enabled=true`, `httpRoute.parentRefs` and `httpRoute.hostnames`.

## DOCX support

By default the chart runs the plain image, which contains no LibreOffice: the install accepts **PDF only**, offers no PDF export, and `GET /api/v1/config` reports `supportedFormats: [PDF]`. For DOCX ingest and the PDF export, select the office variant of the same release (`qnophq/qnop-ce:<version>-office`, about 500 MB larger; published since qnop 1.4.0 — an older `image.tag` with the variant names an image that does not exist):

```yaml
image:
  variant: office
jvm:
  extraOpts: -Xmx1536m   # cap the heap; the rest of the limit is left to LibreOffice
resources:
  limits:
    memory: 3Gi          # office.maxConcurrent (default 2) conversions per pod, ADR-0055
```

Raising the memory limit alone mostly enlarges the Java heap (the image sizes it at 75 % of the limit), so cap the heap with `-Xmx` as above.

The variant works under the restricted Pod Security Standard with the read-only root filesystem; the converter's per-run profile lives in `/tmp`. Read [Office converter isolation](DEPLOYMENT.md#office-converter-isolation) before enabling it; `networkPolicy.egress.restrict` is the Kubernetes form of its first recommendation.

## Security defaults

Every pod the chart creates meets the **restricted** Pod Security Standard, so the namespace can enforce it:

```bash
kubectl label namespace qnop pod-security.kubernetes.io/enforce=restricted
```

qnop runs as UID 999 with a read-only root filesystem; `/tmp` is a writable `emptyDir` (`tmpVolume.sizeLimit`, default 2 GiB) for spooled uploads, PDF rendering and the generated admin password file. The service account token is not mounted; qnop never calls the Kubernetes API.

**NetworkPolicy** (`networkPolicy.enabled=true`): qnop accepts HTTP from `networkPolicy.ingressFrom` only (default: the `ingress-nginx` namespace — adjust to your controller), and the bundled stores accept qnop only. With `networkPolicy.egress.restrict=true` qnop may reach only DNS, the bundled stores and the peers in `networkPolicy.egress.extraTo` — list your PostgreSQL, S3, SMTP server and OIDC providers there.

## GitOps (Argo CD, Flux)

The chart generates secrets once and reads them back on every upgrade with Helm's `lookup`. That needs a live connection to the cluster at render time:

- **Flux** (helm-controller) runs real `helm install`/`upgrade`; generated secrets work as described.
- **Argo CD** renders with `helm template` and applies the result. `lookup` sees nothing there, so a generated value would be **regenerated on every sync** — new encryption keys make stored secrets unreadable, and a new database password locks qnop out of the bundled PostgreSQL, which keeps the password of its first start.

Under Argo CD (or any other `helm template` pipeline), name existing Secrets for everything the chart would otherwise generate, created with a tool of your choice (Sealed Secrets, External Secrets, SOPS):

```yaml
auth:
  existingSecret: qnop-auth          # jwt-secret, encryption-key, encryption-salt
postgresql:
  existingSecret: qnop-postgresql    # password (bundled store only)
minio:
  existingSecret: qnop-minio         # access-key, secret-key (bundled store only)
```

With external stores, `database.existingSecret` and `objectStorage.existingSecret` cover the rest, as in the production example.

## Health, shutdown and metrics

- The probes use `/actuator/health/liveness` and `/actuator/health/readiness`. Never point a probe or load balancer at the aggregate `/actuator/health`: it also reports cluster-wide state, such as a job stuck anywhere, and would take every pod out at once.
- The first start runs the Liquibase migrations; the startup probe allows ten minutes (`probes.startup`).
- On shutdown, the pod sleeps `preStopSleepSeconds` (10 s) so the endpoint leaves the Service, then drains for `http.shutdownGraceSeconds` (30 s). `terminationGracePeriodSeconds` is derived from both.
- **Metrics:** set `management.port` (e.g. `8081`) to serve health and `/actuator/prometheus` on their own port, behind a separate `<release>-management` Service that the ingress never routes to. With the Prometheus Operator, `metrics.serviceMonitor.enabled=true` scrapes it; with the NetworkPolicy enabled, admit Prometheus in `networkPolicy.managementFrom`, or its scrapes are dropped. Without a management port, give Prometheus a scrape token (`metrics.scrapeTokenSecret`, key `token`). The Grafana dashboard and alert rules are in [OBSERVABILITY.md](OBSERVABILITY.md).

## Upgrades

1. Read the release notes of every version you skip: <https://github.com/qnophq/qnop/releases>.
2. Back up the database and the bucket **as a pair**.
3. `helm upgrade qnop oci://registry-1.docker.io/qnophq/qnop --version <new> -n qnop -f values.yaml` with the values file you installed with. Avoid plain `--reuse-values`: it does not pick up the defaults of values a newer chart adds (Helm 3.14+ offers `--reset-then-reuse-values` for that).

Generated secrets are read back from the cluster, so an upgrade never changes them; a value you set explicitly (`auth.jwtSecret` …) replaces the stored one. The new pod starts next to the old one (`maxUnavailable: 0`) and applies the migrations; the Liquibase lock keeps the two from migrating at once. Migrations only go forward: **downgrades are not supported** — restore the backup instead. If a pod is killed mid-migration and the next one waits on a lock that nobody holds, see the Liquibase documentation on releasing `DATABASECHANGELOGLOCK`.

## Backup and restore

The PostgreSQL database and the object-storage bucket together are the complete state; back them up together, plus the auth Secret (`<release>-auth`, or your own). With the bundled stores, for a quick copy:

```bash
kubectl -n qnop exec qnop-postgresql-0 -- pg_dump -U qnop -Fc qnop > qnop.dump
```

For anything you want to keep, move to a managed PostgreSQL and S3 with their own backups. To restore, stop qnop (`kubectl scale deployment/qnop --replicas=0`), restore the database and the bucket from the same point in time, and scale back up with the same auth Secret.

## Uninstall

```bash
helm uninstall qnop -n qnop
```

This **keeps** the data and the keys that open it:

- the PersistentVolumeClaims of the bundled stores (`data-qnop-postgresql-0`, `data-qnop-minio-0`);
- the generated Secrets (`qnop-auth`, `qnop-postgresql`, `qnop-minio`), marked `helm.sh/resource-policy: keep`.

Installing again under the same release name picks both up and comes back with the same data. To remove everything, delete those PVCs and Secrets (or the namespace) as well — this destroys the data.

## More than one replica

Not yet. The OIDC login keeps its state in an in-memory session, settings are cached per pod, and rate limits count per pod; issue [#891](https://github.com/qnophq/qnop/issues/891) tracks the work. The chart refuses `replicaCount > 1` and `autoscaling.enabled` unless `multiInstance.acknowledged=true` is set. The rolling strategy, readiness probe, PodDisruptionBudget and HorizontalPodAutoscaler are in place for when #891 lands.

## Publishing (maintainers)

`release.yml` packages the chart with the release version, pushes it to Docker Hub (`oci://registry-1.docker.io/qnophq/qnop`, next to the image `qnophq/qnop-ce`) and to `oci://ghcr.io/qnophq/charts/qnop`, signs both with cosign and attaches the `.tgz` to the GitHub release. The Docker Hub push uses the same `DOCKERHUB_USERNAME`/`DOCKERHUB_TOKEN` secrets as the image and is skipped without them. One-time steps:

- **Docker Hub:** Helm names the repository after the chart, so the chart lands in `qnophq/qnop`. Create that repository as **public** (or let the first push create it) and make sure the token in `DOCKERHUB_TOKEN` may push to it — a token scoped to `qnop-ce` alone makes the release fail at this step, after the image is out.
- **GHCR:** after the first release, make the `charts/qnop` package **public**, or anonymous installs from there fail with `unauthorized`.
- **Artifact Hub:** register the repository, put its ID into [`deploy/helm/artifacthub-repo.yml`](../deploy/helm/artifacthub-repo.yml) and push that file with the `oras` command it contains.

Verify a chart's signature with:

```bash
cosign verify docker.io/qnophq/qnop:<version> \
  --certificate-identity-regexp '^https://github.com/qnophq/qnop/\.github/workflows/release\.yml@refs/tags/v' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

## Testing the chart

```bash
bash scripts/helm-check.sh      # lint, helm-unittest, kubeconform (needs helm + docker)

kind create cluster --name qnop
docker build -t qnop-ce:e2e . && kind load docker-image qnop-ce:e2e --name qnop
FROM_TAG=1.3.0 BRANCH_IMAGE=qnop-ce:e2e bash scripts/helm-e2e.sh
```

`helm-e2e.sh` installs the given release into a namespace that enforces the restricted standard, reviews a PDF, upgrades to the branch image (secrets and data must survive, a DOCX must convert), then uninstalls and reinstalls onto the kept volumes. CI runs both on every chart change and weekly (`.github/workflows/helm.yml`).

The full list of values is in the [chart README](../deploy/helm/qnop/README.md).
