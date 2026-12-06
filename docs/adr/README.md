# Architecture Decision Records

Important architecture decisions are recorded here as ADRs (see [ADR-0001](0001-record-architecture-decisions.md)). Each record is immutable once **Accepted**; to change a decision, add a new ADR that supersedes the old one (and update the old one's status).

## Status legend

- **Accepted** — decided and in force.
- **Proposed** — the direction is set, but details are deferred to a later phase. Not yet binding.
- **Superseded by ADR-NNNN** — replaced.

Two refinement conventions (see the 2026-07-16 amendment to [ADR-0001](0001-record-architecture-decisions.md)):

- An Accepted ADR may carry dated, clearly-labelled `## Amendment (YYYY-MM-DD, …)` sections appended at the end of the file. Amendments refine; only an amendment explicitly flagged as reversing (or a superseding ADR) may reverse a decision.
- **Accepted (finalized by NNNN)** in the index marks a direction-setting ADR whose deferred details were later pinned by ADR-NNNN.

## Index

| ADR | Title | Status |
|-----|-------|--------|
| [0001](0001-record-architecture-decisions.md) | Record architecture decisions as ADRs | Accepted |
| [0002](0002-open-core-via-polyrepo-and-published-spi.md) | Open-core distribution via polyrepo + published SPI artifact | Accepted |
| [0003](0003-agpl-boundary-is-the-spi.md) | The AGPL boundary is the SPI | Accepted |
| [0004](0004-layered-architecture-enforced-by-archunit.md) | Layered architecture with published contracts, enforced by ArchUnit | Accepted |
| [0005](0005-binary-documents-in-object-storage.md) | Binary documents in S3-compatible object storage | Accepted |
| [0006](0006-gradle-kotlin-dsl-jdk21.md) | Gradle Kotlin DSL, convention plugins, JDK 21 | Accepted |
| [0007](0007-spdx-dco-license-scanning.md) | SPDX headers, DCO, license scanning in CI | Accepted |
| [0008](0008-contribution-and-branching-workflow.md) | Contribution & branching workflow | Accepted |
| [0009](0009-multi-layer-annotation-anchoring.md) | Multi-layer annotation anchoring | Accepted |
| [0010](0010-docx-representation-strategy.md) | DOCX representation strategy | Accepted |
| [0011](0011-review-workflow-state-model.md) | Review workflow & domain model | Accepted |
| [0012](0012-edition-vs-entitlements.md) | Edition vs. entitlements / license gating | Accepted (finalized by 0039) |
| [0013](0013-redis-and-search-deferred.md) | Redis & search index deferred | Accepted |
| [0014](0014-frontend-enterprise-separation.md) | Frontend enterprise separation | Accepted (finalized by 0039) |
| [0015](0015-published-rest-api-contract-module.md) | Published REST API contract module (qnop-api) | Accepted |
| [0016](0016-contributor-license-agreement.md) | Contributor License Agreement enforced via CLA Assistant | Accepted |
| [0017](0017-renovate-dependency-automation.md) | Dependency automation via self-hosted Renovate + org-wide preset | Accepted |
| [0018](0018-main-branch-protection-ruleset.md) | main-branch protection via a repository ruleset (deferred) | Proposed |
| [0019](0019-source-copyright-headers.md) | Source files carry a copyright notice (devtank42 GmbH) | Accepted |
| [0020](0020-bootable-server-and-test-database.md) | Bootable server: PostgreSQL + Liquibase + JPA, tests on Testcontainers | Accepted |
| [0021](0021-openapi-first-contract-tooling.md) | OpenAPI-first REST contract tooling and the qnop-api submodule split | Accepted |
| [0022](0022-security-crypto-foundation.md) | Security & crypto foundation — layer placement and primitives | Accepted |
| [0023](0023-identity-and-access-model.md) | Identity & access model (schema level) | Accepted |
| [0024](0024-branding-asset-storage.md) | Branding-asset storage location (Postgres bytea) | Accepted |
| [0025](0025-application-settings-architecture.md) | Application settings — registry-authoritative, snapshot-backed runtime | Accepted |
| [0026](0026-jwt-session-and-revocation.md) | JWT access tokens, rotating refresh tokens, and revocation | Accepted |
| [0027](0027-auth-rate-limiting.md) | Auth rate limiting & trusted-proxy IP resolution | Accepted |
| [0028](0028-branding-upload-and-svg-sanitization.md) | Branding upload pipeline & SVG sanitization | Accepted |
| [0029](0029-distributed-scheduler-locks.md) | Distributed scheduler locks for @Scheduled jobs (ShedLock) | Accepted |
| [0030](0030-concurrency-control-strategy.md) | Concurrency control for entity writes (optimistic locking + atomic updates) | Accepted |
| [0031](0031-profile-avatar-storage.md) | Profile-avatar storage in Postgres bytea behind an AvatarStorage port | Accepted |
| [0032](0032-document-representation-and-rendering-pipeline.md) | Document representation & rendering pipeline | Accepted |
| [0033](0033-durable-async-job-execution-on-postgres.md) | Durable async job execution on Postgres | Accepted |
| [0034](0034-inter-version-diff.md) | Inter-version diff | Accepted |
| [0035](0035-esignature-approval-enterprise-feature.md) | E-signature approval as a post-finalization enterprise feature | Accepted |
| [0036](0036-object-storage-lifecycle-staging-and-reaper.md) | Object-storage lifecycle: staging registry + orphan reaper | Accepted |
| [0037](0037-observability-actuator-health-and-prometheus.md) | Observability: Actuator health, job-queue health indicator, Prometheus metrics | Accepted |
| [0038](0038-per-review-privacy.md) | Per-review privacy: anonymity & thread participation policy | Accepted |
| [0039](0039-enterprise-packaging-and-runtime-extensions.md) | Enterprise packaging and runtime UI extension model | Accepted |
| [0040](0040-release-pipeline-and-spa-embedding.md) | Release pipeline & SPA embedding | Accepted |
| [0041](0041-datetime-l10n-policy.md) | Date/time L10n: store UTC, transport ISO-with-offset, render in the user's zone | Accepted |
| [0042](0042-audit-trail-exposure.md) | Audit-trail exposure: the AUDITOR read surface and its boundary | Accepted |
| [0043](0043-system-audit-stream.md) | System-audit stream: generalising the audit trail beyond documents | Accepted |
| [0044](0044-storage-consistency-scan-and-remediation.md) | Storage-consistency scan & remediation, and the StorageProvider.list SPI extension | Accepted |
| [0045](0045-scheduler-jobs-dashboard.md) | Scheduler-jobs dashboard: an operator gate in front of the maintenance sweeps | Accepted |
| [0046](0046-publish-spi-and-api-to-github-packages.md) | Publish qnop-spi & qnop-api to GitHub Packages (maven-publish convention) | Accepted |
| [0047](0047-federated-global-search.md) | Federated global search behind a SearchService port | Accepted |
| [0048](0048-cross-namespace-slug-uniqueness.md) | Cross-namespace slug uniqueness (users and teams) | Accepted |
| [0049](0049-extension-plugin-packaging-model.md) | Extension packaging model — boot-time SPI plugins, not a runtime plugin framework | Proposed |
| [0050](0050-purging-archived-reviews.md) | Purging archived reviews: irreversible deletion with a shared-object guard | Accepted |
| [0051](0051-in-app-notifications.md) | In-app notifications — fan-out on write, identity resolved on read | Accepted |
| [0052](0052-annotation-export.md) | Exporting annotations — server-side, in reading order, one model per format | Accepted |
| [0053](0053-branding-raster-renditions.md) | Raster renditions of branding assets, produced on upload | Accepted |
| [0054](0054-logging-and-diagnostic-context.md) | Logging and the diagnostic context | Accepted |
| [0055](0055-bounding-out-of-process-conversions.md) | Bounding out-of-process conversions — per instance, with a bounded wait | Accepted |
| [0056](0056-usage-tracking.md) | Usage tracking — server-proxied, path-anonymised, consent-gated | Accepted |
| [0057](0057-instance-quotas.md) | Instance quotas and capability switches — deployment properties | Accepted |
| [0058](0058-mention-resolver-spi.md) | MentionResolver — a third published contract in qnop-spi | Accepted |
| [0059](0059-published-event-stream.md) | Published review-event stream — a curated catalogue in qnop-spi | Accepted |
| [0060](0060-machine-credential-authentication.md) | Machine-credential authentication — a decoder fallback, not a filter seam | Accepted |
| [0061](0061-account-less-review-participants.md) | Account-less review participants — one principal-id space, a core-implemented facade | Accepted |
| [0062](0062-review-facades-and-live-channel-slot.md) | Review facades and the live-channel UI slot — the last live-feed seams | Accepted |
| [0063](0063-frontend-i18n-runtime.md) | Frontend i18n — i18next/react-i18next, a layered language resolution, English bundled | Accepted |
| [0064](0064-team-membership-consent.md) | Team-membership consent — leads invite, only admins grant LEAD | Accepted |
| [0065](0065-metrics-conventions-and-scrape-access.md) | Metrics: conventions, cost of a scrape, and who may read it | Accepted |
| [0066](0066-kubernetes-packaging-helm.md) | Kubernetes packaging via a Helm chart | Accepted |
| [0067](0067-multi-instance-operation.md) | Multi-instance operation | Accepted |

## Template

```markdown
# ADR-NNNN: <title>

- **Status:** Proposed | Accepted | Superseded by ADR-NNNN
- **Date:** YYYY-MM-DD
- **Deciders:** <who>

## Context
What problem are we solving? What forces and constraints apply?

## Decision
The decision, stated plainly.

## Consequences
What becomes easier, what becomes harder, what we explicitly defer.

## Alternatives considered
What we rejected and why.
```
