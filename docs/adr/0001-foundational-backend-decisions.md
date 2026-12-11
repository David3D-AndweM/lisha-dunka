# ADR 0001 — Foundational backend decisions

Status: Accepted (2026-12-12). Supersedes nothing.

## Context

The TDS mandates a modular monolith, database-enforced financial integrity, and release-blocking invariants
for authorization, rights, inventory and money. These choices are expensive to reverse, so they are recorded here.

## Decisions

1. **Kotlin 2.2 + Spring Boot 4.1 on Java 21, one deployable.** Module boundaries are package-level and verified
   in CI by Spring Modulith (`ModuleBoundaryTest`). Each module owns one PostgreSQL schema; no module writes
   another module's schema.
2. **Spring JDBC (`JdbcClient`), not JPA.** The critical paths (ledger posting, inventory decrement, idempotent
   inserts) are single SQL statements whose semantics must be exact and reviewable. An ORM's dirty checking and
   flush ordering obscure them.
3. **Invariants enforced in the database where possible.** Ledger balance (deferred constraint trigger),
   immutability (append-only triggers), no line appended to a posted journal (same-transaction guard),
   line/account currency match (composite FK), inventory bounds (CHECK). Application validation duplicates these
   for good error messages; the database is the backstop against bypass.
4. **Idempotency is per-domain and persisted**, keyed by (actor, key) with a request fingerprint. Same key and
   same content returns the original result; same key and different content returns `IDEMPOTENCY_KEY_REUSED`.
5. **Exact royalty arithmetic.** `BigInteger` rationals, floor, then largest-remainder apportionment with a stable
   tie-break. Conservation holds by construction and is re-checked at runtime. One method only (YAGNI); a
   finance-approved alternative rounding policy would be a new, versioned implementation.
6. **Playback grants are HMAC-SHA256 tokens** (session, recording, quality, expiry), verified by the CDN edge.
   Asymmetric signing (Ed25519) is preferable once the CDN vendor is chosen, because edge verifiers then hold
   no signing secret. Revisit at the CDN decision (D-06).
7. **Territory comes from a trusted edge header**, and the request fails closed when it is missing. The edge
   must strip any client-supplied copy.
8. **Ledger has no draft state in the database.** Drafts are in-memory requests; only balanced, posted journals
   persist. This narrows the TDS lifecycle (`DRAFT -> VALIDATED -> POSTED`) without weakening it.
9. **Tests use real PostgreSQL**, not H2 or mocks, because the invariants live in PostgreSQL. CI uses a service
   container; locally, any PostgreSQL 14+ works (Testcontainers can replace this when Docker is always available).

## Consequences

- Moving a module to its own service later is a schema move plus replacing in-process calls with an API or events.
- Engineers must write SQL; reviews must cover migrations as carefully as Kotlin.
- The MFA check relies on the OIDC `amr` claim. The identity provider must be configured to emit it, or platform
  roles will be unusable. This fails safe.
