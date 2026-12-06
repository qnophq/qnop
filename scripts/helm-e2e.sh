#!/usr/bin/env bash
# Copyright (c) 2026-present devtank42 GmbH
# SPDX-License-Identifier: AGPL-3.0-only
#
# End-to-end test of the Helm chart (issue #892) on a throwaway cluster (kind, k3d):
#
#   1. install the quick-start (bundled PostgreSQL + MinIO, generated secrets) with the
#      LAST RELEASED image into a namespace that enforces the restricted Pod Security
#      Standard, run `helm test`, log in and review a PDF;
#   2. upgrade to the BRANCH image: the generated secrets and the data survive, the
#      version moves, DOCX ingest works (the source-built image carries LibreOffice);
#   3. uninstall and reinstall onto the kept volumes: the kept Secrets still open the
#      database, the admin can log in and the document is still there.
#
# Run from the repo root against the current kubectl context, with the branch image
# already loaded into the cluster:
#   docker build -t qnop-ce:e2e . && kind load docker-image qnop-ce:e2e --name <cluster>
#   FROM_TAG=1.3.0 BRANCH_IMAGE=qnop-ce:e2e bash scripts/helm-e2e.sh
#
# Needs bash, curl, jq, kubectl and helm on PATH.
set -euo pipefail

CHART="deploy/helm/qnop"
NS="${E2E_NAMESPACE:-qnop-e2e}"
RELEASE="qnop"
FROM_TAG="${FROM_TAG:?set FROM_TAG to the last released version, e.g. 1.3.0}"
BRANCH_IMAGE="${BRANCH_IMAGE:?set BRANCH_IMAGE to the branch image loaded into the cluster, e.g. qnop-ce:e2e}"
SAMPLE_PDF="testdata/documents/sample.pdf"
SAMPLE_DOCX="testdata/documents/sample.docx"
DOCX_TYPE="application/vnd.openxmlformats-officedocument.wordprocessingml.document"
ADMIN_PASS="E2e-$(head -c 18 /dev/urandom | base64 | tr -dc 'A-Za-z0-9' | head -c 20)!"
LOCAL_PORT="${E2E_LOCAL_PORT:-18080}"
BASE_URL="http://127.0.0.1:${LOCAL_PORT}"

WORKDIR="$(mktemp -d)"
PF_PID=""
cleanup() {
  [ -n "$PF_PID" ] && kill "$PF_PID" 2>/dev/null || true
  rm -rf "$WORKDIR"
}
trap cleanup EXIT

log() { echo "[helm-e2e] $*"; }
fail() {
  echo "[helm-e2e] FAIL: $*" >&2
  kubectl -n "$NS" get pods -o wide >&2 || true
  kubectl -n "$NS" logs "deployment/${RELEASE}" --all-containers --tail=80 >&2 || true
  exit 1
}

# A port-forward follows one pod, so it is reopened after every rollout.
forward() {
  [ -n "$PF_PID" ] && kill "$PF_PID" 2>/dev/null || true
  kubectl -n "$NS" port-forward "service/${RELEASE}" "${LOCAL_PORT}:8080" >"$WORKDIR/pf.log" 2>&1 &
  PF_PID=$!
  for _ in $(seq 1 30); do
    curl -sf -o /dev/null "${BASE_URL}/actuator/health/readiness" && return 0
    sleep 1
  done
  fail "port-forward to service/${RELEASE} did not come up: $(cat "$WORKDIR/pf.log")"
}

TOKEN=""
login() {
  TOKEN="$(curl -sf -X POST "${BASE_URL}/api/v1/auth/login" -H 'Content-Type: application/json' \
    -d "{\"usernameOrEmail\":\"admin\",\"password\":\"${ADMIN_PASS}\"}" | jq -r '.accessToken')" ||
    fail "admin login failed"
  [ -n "$TOKEN" ] && [ "$TOKEN" != "null" ] || fail "login returned no access token"
}
aget() { curl -sf "${BASE_URL}$1" -H "Authorization: Bearer ${TOKEN}"; }

upload_and_wait() { # file type title -> prints the document id
  local json doc status
  json="$(curl -sf -X POST "${BASE_URL}/api/v1/documents" -H "Authorization: Bearer ${TOKEN}" \
    -F "title=$3" -F "file=@$1;type=$2")" || fail "upload of $1 was refused"
  doc="$(echo "$json" | jq -r '.documentId')"
  for _ in $(seq 1 60); do
    status="$(aget "/api/v1/documents/${doc}/versions" | jq -r '.versions[0].extractionStatus')"
    [ "$status" = "READY" ] && { echo "$doc"; return 0; }
    [ "$status" = "FAILED" ] && fail "extraction of $1 FAILED"
    sleep 3
  done
  fail "extraction of $1 did not reach READY (last=${status})"
}

secret_digest() {
  kubectl -n "$NS" get secret "${RELEASE}-auth" "${RELEASE}-postgresql" "${RELEASE}-minio" \
    -o jsonpath='{range .items[*]}{.data}{"\n"}{end}' | sha256sum | cut -d' ' -f1
}

install() { # extra helm args...
  helm upgrade --install "$RELEASE" "$CHART" -n "$NS" \
    --set ingress.enabled=false \
    --set admin.existingSecret=qnop-admin \
    --wait --timeout 10m "$@" >"$WORKDIR/helm.log" 2>&1 ||
    { cat "$WORKDIR/helm.log" >&2; fail "helm upgrade --install $*"; }
  helm test "$RELEASE" -n "$NS" --logs >"$WORKDIR/test.log" 2>&1 ||
    { cat "$WORKDIR/test.log" >&2; fail "helm test failed"; }
  log "helm test passed"
  forward
}

# --- 0. a fresh namespace that admits only restricted pods -----------------------------
kubectl delete namespace "$NS" --ignore-not-found --wait=true >/dev/null
kubectl create namespace "$NS" >/dev/null
kubectl label namespace "$NS" pod-security.kubernetes.io/enforce=restricted \
  pod-security.kubernetes.io/enforce-version=latest >/dev/null
kubectl -n "$NS" create secret generic qnop-admin --from-literal=password="$ADMIN_PASS" >/dev/null
log "namespace ${NS} enforces the restricted Pod Security Standard"

# --- 1. quick-start with the last release ------------------------------------------------
log "installing the released image ${FROM_TAG}"
install --set image.tag="$FROM_TAG"
login
[ "$(curl -sf "${BASE_URL}/api/v1/config" | jq -r '.version')" = "$FROM_TAG" ] ||
  fail "/api/v1/config does not report ${FROM_TAG}"
curl -sf "${BASE_URL}/" | grep -qi '<!doctype html' || fail "the released image does not serve the web UI"
pdf_doc="$(upload_and_wait "$SAMPLE_PDF" application/pdf 'Helm e2e PDF')"
log "PDF reviewed on ${FROM_TAG}: document ${pdf_doc}"
before="$(secret_digest)"

# --- 2. upgrade to the branch build -------------------------------------------------------
log "upgrading to ${BRANCH_IMAGE}"
install --reuse-values --set image.repository="${BRANCH_IMAGE%:*}" \
  --set image.tag="${BRANCH_IMAGE##*:}" --set image.pullPolicy=Never
[ "$(secret_digest)" = "$before" ] || fail "the generated secrets changed on upgrade"
log "generated secrets unchanged across the upgrade"
login
version="$(curl -sf "${BASE_URL}/api/v1/config" | jq -r '.version')"
[ "$version" != "$FROM_TAG" ] || fail "the upgrade did not change the running version"
aget "/api/v1/documents/${pdf_doc}" >/dev/null || fail "the PDF review is gone after the upgrade"
log "running ${version}; the PDF review survived"
curl -sf "${BASE_URL}/api/v1/config" | jq -e '[.supportedFormats[] | ascii_downcase] | index("docx")' >/dev/null ||
  fail "the branch image does not report DOCX support"
docx_doc="$(upload_and_wait "$SAMPLE_DOCX" "$DOCX_TYPE" 'Helm e2e DOCX')"
log "DOCX converted and reviewed: document ${docx_doc}"

# --- 3. uninstall, reinstall onto the kept volumes ---------------------------------------
kill "$PF_PID" 2>/dev/null || true
PF_PID=""
helm uninstall "$RELEASE" -n "$NS" --wait >/dev/null
[ "$(secret_digest)" = "$before" ] || fail "helm uninstall did not keep the generated secrets"
log "uninstalled; the generated secrets and the volumes were kept"
install --set image.repository="${BRANCH_IMAGE%:*}" --set image.tag="${BRANCH_IMAGE##*:}" \
  --set image.pullPolicy=Never
[ "$(secret_digest)" = "$before" ] || fail "the reinstall replaced the kept secrets"
login
aget "/api/v1/documents/${pdf_doc}" >/dev/null || fail "the PDF review is gone after the reinstall"
aget "/api/v1/documents/${docx_doc}" >/dev/null || fail "the DOCX review is gone after the reinstall"
log "reinstalled onto the kept volumes; both reviews are there"

log "PASS"
