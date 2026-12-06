# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project

**qnop** — "Qualified Notes on Papers": an enterprise **document review** system. Reviewers (individual users or teams) mark up lines/regions of documents, comment, and run a coordinated review workflow (comments accepted/rejected → new document versions → finalized when no open annotations remain). Open-core: an AGPL Community edition plus commercial add-ons (e.g. AI features) and a possible SaaS.

**Scope of supported formats.** Community reviews **PDF and DOCX**. Everything else — Markdown (`qnop-ee#20`), images, and whatever follows — is **Enterprise** scope and lives in the private `qnop-enterprise` repository. Markdown was Community scope until 2026-08-05; see the amendment in ADR-0010 for what changed and why the seams did not. Design the ingest/anchoring/rendering seams so a new format is an added implementation, not a core rewrite.

Read `docs/ARCHITECTURE.md` and `docs/adr/` first — they hold the binding decisions and rationale.

## Working rules (binding — see ADR-0008)

1. **Issue first** — every change starts with a GitHub issue.
2. **Never commit or push to `main`** — it is integration-only/protected (ruleset deferred until the repo is public or the org is on Team — see ADR-0018; convention is binding now).
3. **Feature branch → PR** — branch names follow Conventional Branch (rule 9): `feat/…`, `fix/…`, `chore/…`, `hotfix/…`, `release/…`; the PR references its issue.
4. **Claude attribution everywhere** — commits get a `Co-Authored-By: Claude <noreply@anthropic.com>` trailer; issues and PRs get an attribution line in the body: `🤖 Co-Author: Claude (Opus 4.x) via Claude Code`.
5. **Record important architecture decisions as ADRs** in `docs/adr/` (template in its README). Add the ADR in the same PR as the change.
6. **Sign the CLA** (`CLA.md`, ADR-0016) — enforced on PRs by the CLA-Assistant workflow; maintainers/bots are allowlisted.
7. **English everywhere in the project** — issues, PR descriptions, commit messages, documentation, ADRs, and code comments are written in English. This holds even when the working chat language is German: chat may be German, but anything that lands in the repo, an issue, or a PR is English.
8. **Clean copyright on every source file** — the copyright + SPDX header from the root `license-header.txt` (`Copyright (c) 2026-present devtank42 GmbH`, AGPL-3.0-only). Enforced for Java via Spotless; see ADR-0019. Run `./gradlew spotlessApply` before committing.
9. **Conventional Commits & Conventional Branches — always** — every commit message, without exception, follows [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/) (`<type>: <subject>`, types `feat|fix|refactor|docs|test|chore|perf|ci|build`). Branch names follow [Conventional Branch](https://conventionalbranch.org/): `<type>/<kebab-description>`, type ∈ `{feat, fix, hotfix, release, chore}` (`feat`/`fix` are the accepted short forms of `feature`/`bugfix`), lowercase + hyphens only, optional issue number — e.g. `feat/issue-123-new-login`. `main`/`master`/`develop` carry no prefix.
10. **Push + PR immediately, then independent review** — when a change is complete and the local gates are green, push the feature branch and open its PR right away, without waiting for prompting (`main` stays untouchable — rule 2). After the PR is opened, a **fresh reviewer agent with no shared context with the author** reviews it — evaluates the code and leaves its findings as PR comments — and the original author agent then addresses those comments. **Merging remains the user's decision** — an agent never merges a PR on its own initiative. Only destructive rewrites of already-pushed history still need explicit approval.
11. **Released Liquibase changesets are immutable** — qnop has published releases, so a shipped changeset is never edited (checksums are validated on every deployed instance). Every schema change is a NEW `NNNN-*.yaml` migration; the old "fold into the existing changeset" practice is retired.

Commits are signed off (`git commit -s`, DCO). See `CONTRIBUTING.md`.

## Current state

The Spring Boot server **boots and runs** (PostgreSQL + Liquibase + JPA, ADR-0020) with two shipped verticals:

**Identity & administration** (epic #7): local login with JWT access + rotating refresh tokens and revocation (ADR-0026), OIDC/OAuth2 providers, self-registration, email verification and password reset, auth rate limiting (ADR-0027), users & teams, application settings (ADR-0025), mail templates, branding upload with SVG sanitization (ADR-0028; assets as Postgres `bytea`, ADR-0024), profile avatars (ADR-0031), public profiles with slugs (#473/#486), ShedLock scheduling (ADR-0029) and optimistic concurrency control (ADR-0030).

**Document review — the PDF vertical** (epic #241 + follow-ups): server-mediated ingest with the canonical extraction pipeline (ADR-0032) on the durable Postgres job queue (ADR-0033), multi-layer annotation anchoring with fuzzy re-anchoring across versions (ADR-0009, #326/#457), the review workflow state machine (ADR-0011), inter-version diff (ADR-0034), per-review privacy/anonymity (ADR-0038), review e-mail notifications (#316), dashboard (#454), and the full review UI (viewer, panel, focus mode, tasks, compare). **DOCX** ingests too (#343): a Word upload is converted to PDF out-of-process (LibreOffice, ADR-0010) and then flows through the same pipeline, with the original kept for download — so a deployment takes DOCX only where a converter is installed (the release publishes a `-office` image variant with LibreOffice, #1017; the plain image is PDF-only), which `GET /api/v1/config` reports in `supportedFormats`. Object storage flows through the `StorageProvider` SPI with the S3/MinIO Community default and an upload-then-commit staging registry + orphan reaper (ADR-0005/0036). `qnop-spi` publishes **seven** contracts: `StorageProvider`, `DocumentExtractor`, `MentionResolver` (ADR-0058), `PublishedEventListener` (ADR-0059), `BearerCredentialAuthenticator` (ADR-0060), `ExternalParticipants` (ADR-0061) and `ReviewFacade` (ADR-0062) — the last two core-implemented facades. Every extension point is catalogued in `docs/EXTENSION-POINTS.md` — consult and update it when touching a seam.

The REST contract is OpenAPI-first (ADR-0021); the `qnop-ui` SPA consumes the generated client; `GET /api/v1/config` exposes the running edition.

**Genuinely still pending (do not assume they exist):** enterprise runtime extensions and their packaging (ADR-0039), Redis/search (ADR-0013). Markdown ingest is no longer Community work — it moved to the enterprise repository (ADR-0010 amendment). Kubernetes installs via the Helm chart in `deploy/helm/qnop` (ADR-0066, `docs/KUBERNETES.md`; single replica until #891). `docker-compose.yml` provides local Postgres (+ MinIO) for `bootRun`; the test suite spins up its own Postgres **and MinIO** via **Testcontainers** (Docker required).

## Stack

- **Backend**: Java 21, Gradle (Kotlin DSL) multi-module, Spring Boot 4.x (introduced in Phase 1). Convention plugin in `build-logic/`; dependency versions in `gradle/libs.versions.toml`; **project version in the root `VERSION` file** (single source of truth, read by the convention plugin).
- **Frontend**: Vite + React 19 + TypeScript + MaterialUI, package manager **pnpm** (`qnop-ui/`).
- **Persistence**: PostgreSQL + Liquibase; S3-compatible object storage (MinIO locally) for binary documents.
- **Quality**: Spotless (google-java-format + SPDX header), ArchUnit (layered boundaries), JUnit 5.
- **Dependencies**: self-hosted Renovate via GitHub Actions; org preset in public `qnophq/.github`, extended by `.github/renovate.json` (ADR-0017). Don't hand-bump deps; review Renovate PRs.

## Common commands

Backend (repo root):

```bash
./gradlew build              # compile + Spotless check + ArchUnit tests (the full gate)
./gradlew spotlessApply      # auto-format & insert SPDX headers (run before committing)
./gradlew test               # tests only
./gradlew :qnop-app:test --tests "io.qnop.architecture.ArchitectureRulesTest"   # a single test
./gradlew :qnop-core:build   # build one module
```

Frontend (`cd qnop-ui`):

```bash
pnpm install
pnpm generate:api   # openapi-generator-cli — regenerate the typed API client (needs a JDK)
pnpm dev            # generate:api + vite dev server
pnpm build          # generate:api + tsc -b + vite build
pnpm typecheck      # generate:api + tsc -b --noEmit
pnpm test           # vitest (watch); pnpm test:run for a one-shot run
pnpm lint           # eslint
pnpm format         # prettier --write
pnpm format:check
```

Local infra:

```bash
cp .env.example .env && docker compose up -d   # Postgres + MinIO (object storage, ADR-0005)
```

## Architecture (essentials)

Layered (Spring), enforced by ArchUnit. **Four modules** (ADR-0004):

```
qnop-app    @RestControllers + Spring Boot bootstrap (runnable) ──▶ qnop-api  (published REST contract)
   │ calls
   ▼
qnop-core   io.qnop.service ▸ io.qnop.repository ▸ io.qnop.entity ──▶ qnop-spi  (published plugin contract)
            io.qnop.security  (framework-light crypto / key derivation, ADR-0022)
```

- Layering rule (ArchUnit): `web → service → repository → entity`; controllers never touch repositories directly, and entities never leak to the web layer (the service maps them to `qnop-api` DTOs). `io.qnop.security` (crypto/key-derivation, ADR-0022) is a framework-light layer the service and web layers may use.
- JPA entities are the model — **no** separate pure-domain model, **no** domain↔entity mapper. Only entity⇄DTO mapping, in the service layer.
- **Guardrail:** keep the complex logic (re-anchoring, workflow state machine) as plain DB-free testable code in `io.qnop.service`, not inside `@Transactional` methods needing a live `EntityManager`.
- **Two published, versioned, Spring-free contracts** (ArchUnit-guarded as pure): `qnop-spi` = plugin boundary; `qnop-api` = public REST contract. See ADR-0003/0015.
- Commercial features are NOT in this repo; they live in a separate private `qnop-enterprise` repo that builds against the published `qnop-spi` artifact and plugs in via Spring `@AutoConfiguration` + `@ConditionalOnMissingBean` (classpath = edition). See ADR-0002/0003.

## License

GNU **AGPL-3.0** (see `LICENSE`). Network-use copyleft applies. Prefer permissive dependencies (Apache-2.0/MIT/BSD/MPL-2.0); never let a copyleft library contaminate the commercial add-on path — copyleft tools (e.g. LibreOffice for DOCX→PDF) are used **out-of-process** only. Every source file carries `SPDX-License-Identifier: AGPL-3.0-only`. See ADR-0007.
