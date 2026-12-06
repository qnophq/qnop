#!/usr/bin/env bash
# Copyright (c) 2026-present devtank42 GmbH
# SPDX-License-Identifier: AGPL-3.0-only
#
# Static checks of the Helm chart (issue #892), the same locally and in CI:
#   - helm lint --strict against every values file the chart documents or tests,
#   - the helm-unittest suites under deploy/helm/qnop/tests,
#   - kubeconform (strict) on each rendering, CRDs (ServiceMonitor, HTTPRoute) included,
#   - the chart README matches values.yaml (helm-docs; regenerate it with HELM_DOCS_FIX=1).
#
# Run from the repo root. Needs helm and docker; the two tools run from images pinned by
# digest, so no Helm plugin is installed.
set -euo pipefail

CHART="deploy/helm/qnop"
UNITTEST_IMAGE="helmunittest/helm-unittest:4.3.0-1.2.1@sha256:fed74186027b67cbed51e5d8609a1decd5306d8d34815a25a2cc05fe6627ef38"
HELM_DOCS_IMAGE="jnorwood/helm-docs:v1.14.2@sha256:7e562b49ab6b1dbc50c3da8f2dd6ffa8a5c6bba327b1c6335cc15ce29267979c"
KUBECONFORM_IMAGE="ghcr.io/yannh/kubeconform:v0.8.0@sha256:faffaf43f95aa6425306e1ab8d6fcad72acb9049158f38e574c085ea1ec0f64e"
KUBE_VERSION="${KUBE_VERSION:-1.31.0}"
# Pinned to a commit of the CRD schema catalogue, so a change there cannot turn this check red.
CRD_SCHEMAS='https://raw.githubusercontent.com/datreeio/CRDs-catalog/b47880ea17febcd167ee477066b2dee882a5c37a/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json'

values_files=("$CHART"/ci/*-values.yaml "$CHART"/examples/values-*.yaml)

for values in "${values_files[@]}"; do
  echo "== ${values}"
  # The source chart names no image (Chart.yaml appVersion is a placeholder), so pin one.
  helm lint "$CHART" --strict -f "$values" --set image.tag=0.0.0-check
  helm template qnop "$CHART" --namespace qnop -f "$values" --set image.tag=0.0.0-check |
    docker run --rm -i "$KUBECONFORM_IMAGE" -strict -summary \
      -kubernetes-version "$KUBE_VERSION" -schema-location default -schema-location "$CRD_SCHEMAS" -
done

echo "== helm-unittest"
# The container runs with the caller's uid so it can write into the checkout; that uid has no
# home directory in the image (CI's runner is 1001), so point Helm's caches at /tmp.
docker run --rm -v "$PWD/$CHART:/apps" -u "$(id -u):$(id -g)" -e HOME=/tmp "$UNITTEST_IMAGE" .

echo "== helm-docs"
docker run --rm -v "$PWD/$CHART:/helm-docs" -u "$(id -u):$(id -g)" -e HOME=/tmp "$HELM_DOCS_IMAGE" --log-level warning
if [ "${HELM_DOCS_FIX:-0}" != 1 ] && ! git diff --quiet -- "$CHART/README.md"; then
  git --no-pager diff -- "$CHART/README.md"
  echo "::error::deploy/helm/qnop/README.md is stale; run HELM_DOCS_FIX=1 bash scripts/helm-check.sh and commit it" >&2
  exit 1
fi
