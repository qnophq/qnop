# ADR-0067: Multi-instance operation

- **Status:** Accepted
- **Date:** 2026-12-06
- **Deciders:** devtank42 (with Claude)

## Context

qnop was built and documented for one instance. The API is stateless (JWT bearer plus a rotating
refresh cookie, ADR-0026), secrets come from shared configuration, all scheduled jobs run under
ShedLock (ADR-0029), and the job queue claims with `FOR UPDATE SKIP LOCKED` (ADR-0033). An audit for
epic #891 nevertheless found state that only one instance sees: a login's OIDC authorization request
in an in-memory session, caches of settings and OIDC registrations refreshed only by the instance
that wrote them, rate-limit buckets per JVM, and a revocation cache that remembered "not revoked".

The Helm chart (ADR-0066) refuses more than one replica unless the operator acknowledges these
limits (`multiInstance.acknowledged`). This ADR records the
contract every instance has to keep so that any number of identical instances can run behind a plain
load balancer, without sticky sessions, including during a rolling update. It is amended as the
items of #891 land.

## Decision

The contract, rule by rule. Each rule names the change that put it in place.

1. **No instance caches a permissive decision about a token or session** (#1026). A cached "this
   token is still valid" on one instance outlives a revocation written by another. Caches in front
   of such checks may hold only answers that cannot be reversed: a revoked token stays revoked, so
   `TokenRevocationService` caches revoked `jti`s and asks the database for every other one. The
   per-request user lookup for bulk revocation (`password_invalidated_before`) already reads the
   database.

   Decisions that follow from **configuration** — whether an OIDC provider is enabled, whether
   self-registration is open — are a different case: they change rarely, by an administrator, and
   are read on every request. They may be cached, under rule 3.

2. **A login keeps no state on the instance that started it** (#1028). The OIDC authorization
   request — `state`, nonce, PKCE verifier — travels in a sealed cookie
   (`CookieOAuth2AuthorizationRequestRepository`, AES-256-GCM under a key derived from the JWT
   secret, ADR-0022 amendment), and the provider's token lives for the callback request only. The
   OIDC chain is `STATELESS` like the API chain, so the IdP's callback may land on any instance.

3. **A cache of configuration converges on every instance within a bounded delay** (#1029). A
   writer bumps the cache's row in `cache_version` in the transaction of the change; every instance
   polls the versions (`QNOP_CLUSTER_INVALIDATION_POLL_INTERVAL`, default two seconds, on a thread of
   its own) and reloads what moved, each cache on its own thread. The delay is the poll interval plus
   the reload. For the settings that is about two seconds, inside the five seconds #891 asks for.
   The OIDC registrations rebuild every enabled provider one after another, and OIDC and Google
   providers fetch their discovery document on the way; a slow identity provider therefore delays
   that cache — a disabled provider included — by up to the outbound HTTP timeouts per provider.
   This covers the application settings (and through them the mail
   sender and the public base URL) and the OIDC client registrations (ADR-0025 amendment). A job
   whose effect cannot be undone — the review purge, the archive and the notification sweep — reads
   its setting from the database at run time instead, so not even that delay applies to it.

4. **Probes report the instance, not the cluster** (#1027). Orchestrators and load balancers probe
   `/actuator/health/liveness` and `/actuator/health/readiness`, which carry the availability
   states only: not the job queue, whose state is the same for every instance, and not PostgreSQL
   or the object store, which every instance shares. One stuck job or a database outage must not take
   every instance out of rotation at once (ADR-0037 amendment). The aggregate `/actuator/health`
   keeps the job queue and PostgreSQL for people and alerting; nothing reports the object store,
   whose outage shows only as failing requests.

5. **A limit holds for the cluster, not per instance** (#672). With more than one instance the
   rate-limit buckets live in PostgreSQL (`QNOP_AUTH_RATELIMIT_STORE=database`, which the Helm
   chart sets as soon as it runs more than one replica): one upsert per attempt refills on the
   database clock and takes a token under the row lock, so no two instances spend the last token
   and an added instance does not multiply the limit (ADR-0027 amendment).

6. **A write that another instance may make at the same moment is idempotent** (#1031). Two
   requests carrying the same thing — the same token logged out from two tabs — can land on two
   instances at once. Such writes are an `INSERT … ON CONFLICT DO NOTHING`, not
   check-then-insert, so the second one is a no-op instead of a unique violation and a 500.

7. **Instances that start together seed once and all come up** (#1040). First-start seeding — the
   initial admin, the scheduler-job rows — checks and inserts in one transaction under a
   PostgreSQL advisory lock (`pg_advisory_xact_lock`) keyed on what it seeds; whoever comes second
   finds the rows and moves on. An "already exists" from the object store counts as success once
   the bucket is reachable. Only the instance that created the admin knows a generated password,
   so several instances should get `QNOP_ADMIN_PASSWORD` (the chart's `admin.existingSecret`).

8. **A scheduled job runs once per tick, whichever instance's clock fires first** (#1046). Every
   `@Scheduled` method takes its ShedLock, and a cron-triggered one keeps it for at least a minute,
   so an instance whose clock runs behind finds it still held. An ArchUnit rule enforces both;
   the one instance-local job is named there (ADR-0029 amendment).

9. **Background work is shared by lease, not by a global lock** (#1048). Every instance runs a job
   worker that claims one job at a time with `SKIP LOCKED`, records itself as the owner and keeps
   a heartbeat lease while the job runs. Only an expired lease is reclaimed, and only the owner may
   complete or fail the job (ADR-0033 amendment).

10. **A side effect of a committed action is stored with it, never only in memory** (#1058).
    Notifications and published events are written as jobs in the action's transaction and run
    right after the commit, by any instance if the writing one stops first. A worker claims only
    the job types it has a handler for, so an instance of the previous release leaves new types
    alone (ADR-0033 amendment).

11. **A page of one release survives assets of another** (#1063). During a rolling update a
    browser may hold the `index.html` of one release while an instance of the other answers its
    request for a lazy chunk, whose content-hashed name exists only in the first release. The
    server answers a missing `/assets/**` file with 404, never with the SPA page, and serves
    `index.html` uncached (#913); when Vite reports the failed import (`vite:preloadError`) the
    SPA reloads, which fetches an `index.html` whose chunks match. The reloaded page can come
    from the mismatched instance again, so a tab may reload up to three times within thirty
    seconds; beyond that, while the browser is offline, or without session storage to count in,
    it does not reload, so a chunk that is really missing cannot loop the page. The error then
    takes its normal path to the route's error boundary, whose retry reloads the page.

Still to come under #891, among others: graceful shutdown, schema and API compatibility across a
rolling update, and a CI run with several replicas. Each adds its rule here when it lands.

## Consequences

- One extra indexed `exists` query per authenticated request for a token that is not revoked.
  The same request already loads the user row, so this adds a second cheap query, not the first.
- A logout or an administrator's revocation takes effect on every instance on the next request.
- An administrator's change to the settings reaches every instance in about two seconds. A change to
  OIDC providers — a disabled one included — follows as fast as the rebuild of all enabled providers
  allows, which a slow identity provider's discovery can stretch.
- SSO logins no longer depend on which instance the IdP's callback reaches.
- Running several instances stays unsupported (and gated in the Helm chart) until the remaining
  #891 items have landed and this ADR says so.

## Alternatives considered

- **Short TTL for "not revoked" entries.** Shrinks the window but keeps it; any TTL is a period in
  which a logged-out token still works somewhere. Rejected for token and session checks, where a
  user expects a logout to be final. (Configuration-backed decisions accept a bounded delay instead,
  see rule 3.)
- **Push revocations to every instance**, for example over PostgreSQL `LISTEN/NOTIFY`. Removes the
  query but makes correctness depend on delivery; a missed notification would silently re-open the
  window. (#1029 rejected push for the configuration caches too and polls instead.) It may later be
  added on top, as an optimisation, never as the only mechanism.
