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

The Helm chart (ADR-0066) refuses more than one replica until these are fixed. This ADR records the
contract every instance has to keep so that any number of identical instances can run behind a plain
load balancer, without sticky sessions, including during a rolling update. It is amended as the
items of #891 land.

## Decision

The contract, rule by rule. Each rule names the change that put it in place.

1. **No instance caches a negative security decision** (#1026). A cached "allowed" on one instance
   outlives a "denied" written by another. Caches in front of security checks may hold only answers
   that cannot be reversed: a revoked token stays revoked, so `TokenRevocationService` caches revoked
   `jti`s and asks the database for every other one. The per-request user lookup for bulk revocation
   (`password_invalidated_before`) already reads the database.

The other items of #891 add rules here when they land: the OIDC authorization request without
server-side session (#1028), cluster-wide cache invalidation with a bounded delay (#1029), health
probes that report only the instance's own state (#1027), shared rate-limit buckets (#672),
schema and API compatibility across a rolling update, and the job-queue lease.

## Consequences

- One extra indexed `exists` query per authenticated request for a token that is not revoked.
  The same request already loads the user row, so this adds a second cheap query, not the first.
- A logout or an administrator's revocation takes effect on every instance on the next request.
- Running several instances stays unsupported (and gated in the Helm chart) until the remaining
  #891 items have landed and this ADR says so.

## Alternatives considered

- **Short TTL for negative entries.** Shrinks the window but keeps it; any TTL is a period in which a
  logged-out token still works somewhere. Rejected for a security check.
- **Push revocations to every instance** (the invalidation channel of #1029). Removes the query but
  makes correctness depend on delivery; a missed notification would silently re-open the window. It
  may later be added on top, as an optimisation, never as the only mechanism.
