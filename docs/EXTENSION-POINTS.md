<!--
Copyright (c) 2026-present devtank42 GmbH
SPDX-License-Identifier: AGPL-3.0-only
-->

# Extension points — the reference

Every seam through which code that is *not* this repository extends qnop: what
exists today, how each seam is wired, which invariants the core refuses to
delegate, and what is planned. Written as a lookup work for human developers
and AI agents alike — if you are about to build against, add, or modify an
extension point, start here, then follow the ADR links for the reasoning.

**Keep this document in sync:** a PR that adds or changes an extension point
updates this file in the same PR (working rule 5 applies — plus an ADR when a
published contract grows or changes).

## The model in one paragraph

qnop's extension model is a plugin system of the Keycloak shape, not the
Jenkins shape ([ADR-0049](adr/0049-extension-plugin-packaging-model.md)):
extensions are **trusted code, chosen by the operator, discovered at boot from
the classpath**. Installing one = placing its JAR next to the server and
restarting; there is no runtime install, no per-plugin classloader, no
sandbox — an in-process extension has full database and process access by
construction. "Classpath = edition"
([ADR-0012](adr/0012-edition-vs-entitlements.md)): the enterprise edition is
just a set of such extensions from the private `qnop-ee` repository, which
builds against the **published, versioned, Spring-free `qnop-spi` artifact
only** ([ADR-0002](adr/0002-open-core-via-polyrepo-and-published-spi.md),
[ADR-0003](adr/0003-agpl-boundary-is-the-spi.md) — the SPI is the AGPL line,
[ADR-0046](adr/0046-publish-spi-and-api-to-github-packages.md) — publishing).
Frontend extensions load at runtime as ESM bundles served by their JAR
([ADR-0039](adr/0039-enterprise-packaging-and-runtime-extensions.md)); the
in-process registries described below are the seams those bundles will feed.

## Conventions that hold across all seams

| Convention | Rule |
|---|---|
| **Wiring: contribution beside a default** | When answers are disjoint (mention namespaces, document formats), the seam is a `List<Contract>` and the Community default is always registered; extensions add to the list. Ordering must never matter. |
| **Wiring: replaceable default** | When exactly one implementation must exist (object storage), the Community default is `@ConditionalOnMissingBean`; an extension bean replaces it wholesale. |
| **Wiring: core-implemented facade** | When an extension needs a *capability of the core* rather than the core needing the extension (external participants; #602's facades), the `qnop-spi` interface is implemented by the core and called by the extension — invariants stay behind the facade. |
| **Invariants stay core-side** | Access rules, anonymity (ADR-0038), persistence shapes and notification semantics are enforced by the core *around* the seam. An extension names things; it never widens permissions. |
| **Purity** | `qnop-spi` types are pure JDK — no Spring, no JPA, no internal modules. ArchUnit-enforced (`pluginContractStaysPure`). |
| **Compatibility** | `qnop-spi` follows semver (ADR-0015 discipline); "built against `X.y` runs on `X.*`". Growing a contract is minor; changing one is major and ADR territory. |
| **REST namespace** | Extension endpoints live under `/api/ext/<extensionId>/…` only. The published OpenAPI contract (`qnop-api`, ADR-0021) describes the community surface exclusively. |
| **Schema namespace** | Enterprise changesets are `e####-<feature>-*.yaml`, author `qnop-enterprise` — ids can never collide with community `####-*`. |
| **Testing pattern** | Every seam ships a *test-only fake contributor* in the community test suite proving the seam end to end — and proving behaviour is byte-identical without one. This pattern is the seed of the extension test kit ADR-0049 defers. |
| **Frontend** | UI contributions register through the runtime UI extension model (ADR-0039). No second frontend mechanism. |

---

## Existing extension points

### 1. `StorageProvider` — object storage (backend, published)

- **Contract:** `io.qnop.spi.storage.StorageProvider` — `put(key, content, length, contentType)`, `putReopenable(key, ContentSource, length, contentType)` (a `default` that a retrying provider overrides, issue #983), `get(key) → Optional<StorageContent>`, `exists(key)`, `delete(key)`; throws `StorageException`, and its subtype `StorageUnavailableException` when the store cannot be reached or fails on its own side (answered with 503). Listing via `StorageListing`. A provider that wraps another one must forward `putReopenable` too, or the wrapped provider loses its retry; and since the core uploads through `putReopenable`, a test that mocks `StorageProvider` sees uploads there, not on `put`.
- **Wiring:** replaceable default. The S3/MinIO adapter (`io.qnop.service.storage`, `S3Configuration`) is `@ConditionalOnMissingBean(StorageProvider.class)` — an extension providing its own bean replaces it entirely.
- **Core keeps:** the upload-then-commit staging registry and the orphan reaper ([ADR-0036](adr/0036-object-storage-lifecycle-staging-and-reaper.md)) sit *above* the provider — a provider stores bytes by opaque key and knows nothing about commit semantics.
- **Measured by core:** the storage services wrap the provider they are given in a measuring decorator ([ADR-0065](adr/0065-metrics-conventions-and-scrape-access.md)), so a replacement shows up in `qnop.storage.operation` and `qnop.storage.transferred` without doing anything. The bean itself is left as it is: an extension's provider keeps its own type, lifecycle and listeners.
- **Owned by:** [ADR-0005](adr/0005-binary-documents-in-object-storage.md), ADR-0036; issues #243, #983.

### 2. `DocumentExtractor` — document formats (backend, published)

- **Contract:** `io.qnop.spi.extract.DocumentExtractor` — `supports(contentType)` against the **server-sniffed** MIME type (never the filename), `extract(InputStream) → RenderedDocument` (surfaces + positioned `TextSpan`s, the canonical extraction of [ADR-0032](adr/0032-document-representation-and-rendering-pipeline.md)).
- **Wiring:** contribution beside a default — the extraction job handler iterates the registered list and uses the first extractor whose `supports` claims the sniffed type; none matching fails the version permanently. Community ships the PDF extractor; DOCX arrives as PDF via the out-of-process LibreOffice conversion ([ADR-0010](adr/0010-docx-representation-strategy.md)) *before* this seam.
- **Advertisement (issue #601, ADR-0032 amendment):** `default Set<String> mediaTypes()` is the enumerable face of the claim — it makes the type pass the upload accept gate, surfaces in `GET /config` `supportedMediaTypes` (from which the upload UI derives its file filter), and must agree with `supports`. A claimed type is extracted directly; the office conversion stays DOCX-only.
- **Measured by core:** extraction is timed around the extractor (`qnop.document.extraction`). A format an extension adds is reported under `format="other"`; an extension that wants its own breakdown publishes meters of its own, named `qnop.ee.<area>.<thing>` ([OBSERVABILITY.md](OBSERVABILITY.md#for-extension-authors)).
- **Owned by:** ADR-0010/0032; the seam promise "a new format is an added implementation, not a core rewrite".

### 3. `MentionResolver` — mention namespaces (backend, published)

- **Contract:** `io.qnop.spi.mention.MentionResolver` — `resolve(MentionContext, slug) → Set<UUID>` (slugs arrive lower-cased by the parser); `MentionContext(documentId, ownerId, authorId)`. **The returned UUIDs are always user ids** (rows of `users`): a resolver for another namespace (a team) *expands* its principal into member user ids — the team's own id never leaves the resolver. Empty set = "not my namespace"; cross-namespace slug uniqueness (#595) guarantees at most one owner per token.
- **Wiring:** contribution beside a default — `UserSlugMentionResolver` (profile slugs, case-insensitive) is always registered; all resolvers see every token and their answers are unioned.
- **Core keeps:** the document-access rule runs over every resolved id (a resolver can never widen who may be mentioned, only apply a narrower rule of its own); persisted shape stays per-user `comment_mention` rows, so mail/opt-out/dedup are extension-agnostic; anonymity (ADR-0038) is enforced *before* resolvers are called. Under `PRIVATE` thread participation the thread rule (owner, the annotation's author, admins on the roster) also runs over every resolved id — a resolver's member expansion never reaches people the thread is hidden from (#921).
- **Owned by:** [ADR-0058](adr/0058-mention-resolver-spi.md); issue #598. First consumer: qnop-ee#1 (team mentions).

### 4. `PublishedEventListener` — the review-event stream (backend, published)

- **Contract:** `io.qnop.spi.event.PublishedEventListener` — `on(PublishedEvent)`; `PublishedEvent` carries a stable catalogued `type` (`PublishedEventTypes`, eight names today), `occurredAt`, `documentId`, `actorId` and an identifier-only attribute map. **No customer content** — bodies and titles never enter the stream; whether a consumer may read the subject is the API's permission question.
- **Wiring:** contribution beside a default of *nobody* — all registered listeners hear every event. Called after commit, off the request thread, each listener isolated (a throwing listener is logged, counted and costs only itself). The event travels as a durable job (issue #1058, ADR-0059 amendment): it survives its instance stopping and is delivered at least once, so a rare repeat is possible, and it may be delivered on a different instance than the one that committed it. Retries towards the consumer's own destination, signing and SSRF policy live in the consumer.
- **Core keeps:** the catalogue (the internal→published mapping is exhaustive over the sealed `ReviewEvent` hierarchy, so a new internal event is a compile error until someone decides its published fate), the isolation guarantees, and **anonymity**: in an anonymous review (ADR-0038) no identity crosses the seam — `actorId` is nulled and identity-bearing attributes (`userId`, `teamId`) are stripped before any listener hears the event. **No ordering guarantee** — events may arrive concurrently or out of order. `ReviewNotificationSink` stays internal and recipient-shaped beside this event-shaped seam.
- **Owned by:** [ADR-0059](adr/0059-published-event-stream.md); issue #685. First consumer: qnop-ee#18 (webhooks).

### 5. Enterprise Liquibase changelog seam (schema)

- **Contract:** the master changelog ends with `includeAll: classpath*:db/changelog/enterprise/` with `errorIfMissingOrEmpty: false` — a no-op without enterprise JARs. An extension ships its changesets under that path on its own classpath entry.
- **Rules:** file names `e####-<feature>-*.yaml`, author `qnop-enterprise`; applied after all community migrations, in filename order. Shipped changesets are immutable on both sides of the boundary (working rule 11) — an extension owns its own history and appends to it exactly like the core does.
- **Owned by:** ADR-0039 §2; issue #254.

### 6. UI mention contributor registry (frontend, in-process)

- **Contract:** `qnop-ui/src/extensions/mentions.ts` — `MentionContributor` (`candidatesFor(documentId)`, `resolve(slug)`) returning `MentionPrincipal` (`id`, `name`, `slug`, `kind`, optional `avatarUrl`/`href`/`hint`). Register with `registerMentionContributor(c)` (returns the deregistration); announce async data with `notifyMentionContributionsChanged()`; hosts subscribe via `useMentionContributors()` (`useSyncExternalStore`).
- **Semantics:** here `id` is the **principal's own id** (e.g. the team id) and is presentation-only — `kind` discriminates the namespace, and a contributed id must never be fed to user endpoints (avatar, profile). Contrast with the backend seam (§3), where only user ids cross.
- **Anonymity:** rendering deliberately resolves *public* identities — exactly as user pills already do (a typed `@user-slug` in an anonymous review renders the public profile pill today). ADR-0038 is enforced where it matters: no roster is offered and nothing is resolved, persisted or notified server-side. One knowing asymmetry: in anonymous reviews plain-text excerpts leave user slugs raw (the roster is empty) while contributed slugs still resolve — both are workspace-public information, so neither leaks a hidden identity.
- **Consumers:** `useMentionRoster` (picker candidates, never in anonymous reviews; contributor candidates are also left out in `PRIVATE` reviews, where only the thread's audience is offered — #921), the composer picker (hint + avatar), `MentionLink` (pill; contributor consulted before the user-profile fetch), `useMentionNames` (plain-text excerpts).
- **Status:** the in-process seed of the ADR-0039 runtime UI extension model — today filled by tests only; the extension loader (import map + ESM bundles + `qnop-ui-spi`) will feed it. New UI seams (#599/#600/#602) reuse this registry pattern.
- **Owned by:** issue #598; ADR-0039 is the packaging frame.

### 7. Edition & capability surface — `GET /api/v1/config`

Not an extension point itself, but the channel through which extensions become visible to clients: edition and entitlements (ADR-0012), `supportedFormats` (to be derived from registered extractors, #601), and — per ADR-0039 — the list of frontend extension entry URLs with the `qnop-ui-spi` contract version they were built against.

### 8. `BearerCredentialAuthenticator` — machine credentials on the existing API (backend, published)

- **Contract:** `io.qnop.spi.auth.BearerCredentialAuthenticator` — `authenticate(bearerCredential) → Optional<MachinePrincipal>`; `MachinePrincipal` = opaque non-UUID `subject` (namespace it, e.g. `svc:reporting`) + the extension's own `scopes`. Empty = "not mine", never throw for that.
- **Wiring:** contribution beside a default of *nobody* — a fallback inside `DelegatingJwtDecoder`, consulted only after the local decode rejected the credential. **The placement is the enforcement:** an extension structurally cannot precede rate limiting/CSRF, observe valid user tokens, or change the 401 shape. A throwing authenticator simply doesn't claim.
- **Core keeps:** the impersonation guards — a UUID subject is rejected, and scopes surface only as `EXT_`-prefixed authorities (never `ROLE_*`), so `requireUserId()` (403) and every `hasRole` gate refuse machine principals. Authorisation for machine access is the extension's business; opening community read paths to machine actors is the expected re-cut, riding on the #684 principal work.
- **Also answered here (the #686 scope question):** extension-owned endpoints need no seam at all — a third `SecurityFilterChain` with `securityMatcher("/api/ext/<id>/**")` via `@AutoConfiguration` + `@Order` is standard Spring and touches no core code.
- **Owned by:** [ADR-0060](adr/0060-machine-credential-authentication.md); issue #686. First consumer: qnop-ee#19 (machine API access).

### 9. `ExternalParticipants` — account-less review participants (backend, published, core-implemented)

- **Contract:** `io.qnop.spi.participant.ExternalParticipants` — `add(documentId, displayName) → UUID`, `remove(documentId, participantId)`, `hasAccess(documentId, participantId)`. The first *core-implemented* contract: the extension calls the core, not the reverse.
- **Semantics:** the returned UUID is the guest's **principal id** everywhere the review domain names an actor (authorship, access, visits, anonymity ordinals). Not a user: no profile, no slug, no avatar, not mentionable; `ParticipantKind.EXTERNAL` in the API. One principal-id space per ADR-0061 — a user's principal id is their user id, a guest's is its participant row id.
- **Core keeps:** validation, the external-only removal guard (an extension can never manage the account-bearing roster), auditing (null actor + detail), anonymity (a guest pseudonymizes exactly like a user, ADR-0038 — a supplied display name cannot pierce it), and the refusal to learn links/credentials/expiry (extension business, ADR-0003). External roster changes publish no ReviewEvent — notifying about guests is the extension's decision.
- **Owned by:** [ADR-0061](adr/0061-account-less-review-participants.md); issue #684. First consumer: qnop-ee#17 (guest links).

### 10. Message-row actions & badge slots — and the generic slot registry (frontend, in-process)

- **Contract:** `qnop-ui/src/extensions/registry.ts` — the first *generic* slot registry (`createExtensionRegistry`, host singleton `hostExtensions`, React access via `ExtensionsProvider` + `useExtensionSlot(slot)`), typed per slot through `SlotContributionMap`. First slots: `messageActions` and `messageBadges` — a `MessageRowContribution` renders extra per-message actions/badges and receives `MessageRowContext` (comment/annotation id, author id, own-message flag, annotation status, finalization state), so contributors decide visibility without the community row hard-coding policy.
- **Semantics:** contributions render beside the existing copy/permalink/reaction affordances on comment rows, the annotation head and the focus card; without a registration the rows are byte-identical. The earlier per-feature registries (mentions §6, composer modes) predate this one; new UI slots use the generic registry, and the older ones migrate when `qnop-ui-spi` is cut.
- **Server sibling (same issue):** `CommentMentionService.reResolveAndPersist(commentId, documentId, authorId, body)` — replayable mention resolution for an edited body: rows follow the re-parsed token set (survivors keep identity/timestamps), only NEWLY mentioned ids are returned (the edit-notification delta), resolution+access run through the registered `MentionResolver`s again, anonymous reviews stay a no-op. Edits per comment must be serialized by the caller.
- **Owned by:** issue #600 (ADR-0039 status note). First consumer: qnop-ee#3 (edit own messages).

### 11. `ReviewFacade` — read-only review scoping for extensions (backend, published, core-implemented)

- **Contract:** `io.qnop.spi.review.ReviewFacade` — `mayView(documentId, principalId)` (exactly the annotation-listing rule, no admin override — **review-level only**: PRIVATE thread participation is not expressed, so event-granular fan-out forwards identifiers only), `reviewCircle(documentId)` (the notification audience — one shared implementation with the mail path, so the two cannot drift; account-less principals via `ExternalParticipants.hasAccess` instead), `displayNameFor`/`exposedAuthorIdFor` (the ADR-0038 per-viewer identity — what leaves the process must be these values, never raw ids).
- **Owned by:** [ADR-0062](adr/0062-review-facades-and-live-channel-slot.md); issue #602. First consumer: qnop-ee#5 (live feed).

### 12. Live-channel UI slot + invalidation facade (frontend, in-process)

- **Contract:** `qnop-ui/src/extensions/liveChannel.ts` — a `LiveChannelContributor.onReviewMounted(context)` fires while a review surface is mounted and returns its teardown; `context` carries `documentId`, `invalidateAnnotations()` and `invalidateComments(annotationId)`, closing over the host's query client and keys — a push becomes a normal authorized refetch without the extension importing internals. Migrates to the generic slot registry (§10) at the `qnop-ui-spi` cut.
- **Owned by:** ADR-0062; issue #602. First consumer: qnop-ee#5.

### 13. Shipped mail languages (resources, classpath)

- **Contract:** a classpath resource pair per language — `mail/templates/<language>.yaml` (per `MailTemplateKey`: `subject`, `bodyPlain`, `bodyHtmlContent`, `ctaLabel`, `preheader`) and `mail/messages_<language>.properties` (the server-rendered phrases: layout footer and CTA fallback, expiry time, decision words, workflow states, actor fallbacks, digest wording). Loaded from `classpath*:`, so an add-on jar may ship a language the core does not. `<language>` is an ISO 639-1 code; English is not a resource but the `MailTemplateKey` catalog and the root `mail/messages.properties`.
- **Wiring:** contribution beside the core languages. A shipped language becomes eligible as a recipient's mail language (`MailLocaleResolver`), its defaults sit in the template resolution order between admin-edited rows, and it appears as a column of the admin template editor (`MailTemplateService.editorLocales`) without UI changes (ADR-0063 "Localized mail").
- **Core keeps — and fails fast:** every template file is validated at startup (`MailTemplateDefaults`): every key and field present, no unknown key or field, placeholders within the key's closed set, a call to action exactly where English has one, and every field must compile and render as Mustache. A bad file **blocks boot**, as does the same language shipped twice (core and add-on alike) — the error names both resources; there is no merging, because which text wins would otherwise depend on classpath order. An add-on that wants to change core wording ships no file; admins edit the template rows instead.
- **Owned by:** ADR-0063 (amendment "Localized mail"); issue #853.


---

## Planned extension points (tracked, not yet built)

| Seam | What it will extend | Issue | First consumer |
|---|---|---|---|
| **Composer-mode contribution** | ~~Now exists~~ — `src/extensions/composerModes.ts` (issue #599, merged): a registered mode adds a tab to the composer's mode strip over the controlled raw-Markdown contract. | [#599](https://github.com/qnophq/qnop/issues/599) | qnop-ee#2 (WYSIWYG) |
| **Message-row actions + badge slots** | ~~Now exists~~ — §10 above. | [#600](https://github.com/qnophq/qnop/issues/600) | qnop-ee#3 (edit own messages) |
| **Edit-safe mention re-resolution** | ~~Now exists~~ — §10 above. | [#600](https://github.com/qnophq/qnop/issues/600) | qnop-ee#3 |
| **Accepted-format gate from extractors** | ~~Now exists~~ — §2 above (ADR-0032 amendment). | [#601](https://github.com/qnophq/qnop/issues/601) | qnop-ee#4 (image review) |
| **Review-event projection** | ~~Now exists~~ — §4 (ADR-0059). | [#602](https://github.com/qnophq/qnop/issues/602) | qnop-ee#5 (live feed) |
| **Audience / identity / access facade** | ~~Now exists~~ — §11 (ADR-0062). | [#602](https://github.com/qnophq/qnop/issues/602) | qnop-ee#5 |
| **Review live-channel UI slot + invalidation facade** | ~~Now exists~~ — §12 (ADR-0062). | [#602](https://github.com/qnophq/qnop/issues/602) | qnop-ee#5 |
| **`qnop-ui-spi` + extension loader** | The published npm contract (slot types + registry) and the import-map/ESM runtime loader with the `/config` compatibility handshake. Built with the first enterprise UI feature. | ADR-0039 | — |
| **Extension test kit** | Published harness grown from the fake-contributor pattern, so authors verify against the contract without a server checkout. | ADR-0049 (deferred) | — |
| **Out-of-process untrusted tier** | Marketplace-style extensions against a webhook/REST contract — explicitly deferred, own ADR when wanted. | ADR-0049 §3 | — |

---

## Adding a new extension point — the checklist

1. **Issue first** (working rule 1); name the first consumer.
2. **Decide the boundary deliberately:** does the contract belong in published `qnop-spi` (an enterprise/community extension must implement it → yes, since extensions link only the published artifact) or is it an internal Spring seam? Growing `qnop-spi` is ADR territory.
3. **Pick the wiring** from the conventions table: contribution-beside-default for disjoint namespaces, `@ConditionalOnMissingBean` for a replaceable singleton.
4. **Keep the invariants core-side:** access, anonymity, persistence shape, notification semantics. Write them into the contract's javadoc.
5. **Prove it with a test-only fake contributor** — and prove byte-identical behaviour without one.
6. **Frontend seams** register through the extensions registry pattern (`qnop-ui/src/extensions/`), never a parallel mechanism.
7. **Update this document** in the same PR; update `docs/ARCHITECTURE.md`/`CLAUDE.md` if the published-contract count changes.
