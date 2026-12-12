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

10. **Royalty runs (added 2026-12-12).** A pool is territory × currency × UTC calendar period. Usage is
    qualified sessions authorized in that territory and period, one per session. Runs freeze their inputs
    (usage, rights snapshots, policy) and outputs. Approval recomputes from the frozen rows and refuses on any
    checksum mismatch. The calculator and approver must be different people, enforced in code and by a
    database CHECK. Corrections create a new run; approving it reverses the prior accrual and supersedes that
    run. Pools are not yet split by plan or revenue source; that needs the revenue reconciliation module.

11. **Media pipeline (added 2026-12-12).** Clients upload directly to a private quarantine bucket via a
    single-key presigned PUT; the API never relays audio. A durable Postgres job table (`FOR UPDATE SKIP LOCKED`,
    leases for crash recovery) feeds a worker that runs only where `lisha.media.worker.enabled=true`. The worker
    verifies size and SHA-256, sniffs the container from bytes, scans with clamd (fail closed), probes and
    transcodes with FFmpeg (no shell, file-only protocol whitelist, timeouts, metadata stripped), then writes
    asset-scoped immutable HLS renditions so re-uploads never collide with CDN caches. Content problems are
    terminal; infrastructure problems retry with backoff then fail closed. Loudness is measured (EBU R128) for
    client-side normalization, not applied. Playback grants moved from a query parameter to a `/g/{grant}/`
    path prefix because HLS segment URLs are relative to the manifest. The token format is pinned by shared
    test vectors on the Kotlin and edge sides.

12. **Artwork and worker isolation (added 2026-12-12).** Cover artwork uses the same quarantine, scan and job
    pipeline; FFmpeg probes dimensions from headers before decoding (bounded 1000–6000 px, square) and renders
    JPEG derivatives with all metadata, including EXIF GPS, removed. Validated artwork is a submission gate. Media
    reports outcomes into catalogue (as with audio), avoiding a catalogue→media dependency. One image builds two
    targets: `api` (no FFmpeg, worker off) and `worker` (FFmpeg, `serve-api=false` so only health answers). The
    worker runs read-only on an internal-only network with tmpfs scratch and resource limits, and holds a
    throwaway grant secret rather than the real one.

13. **Revenue reconciliation (added 2026-12-12).** Money movements are append-only revenue entries keyed by
    (provider, reference, kind), each with a balanced journal through PAYMENT_CLEARING, REVENUE and TAX_PAYABLE.
    Provider settlement reports are matched line by line (MATCHED, AMOUNT_MISMATCH, UNKNOWN_REFERENCE,
    DUPLICATE); matched lines move clearing to BANK net of PAYMENT_FEES. A revenue close for territory ×
    currency × UTC period is refused while any entry is unmatched and freezes gross, tax, refunds, chargebacks,
    fees and net (baseline deductions, subject to D-03) with a checksum; restatements are new versions. Royalty
    runs are funded only by the latest close version, replacing finance-typed revenue figures. Entries belong
    to the period in which money moved (refunds reduce the period they occur in). Subscription captures grant
    entitlements; reversals end them.

14. **Payments (added 2026-12-12).** A provider-neutral `PaymentProvider` port (collect, payout, status, webhook
    verification). Our collection/payout id is the provider reference, so retries cannot duplicate money. All
    provider calls happen outside database transactions; one locked transition function per flow is shared by
    webhooks and the reconciler. Timeouts are UNKNOWN and resolved by status query, never resubmitted. Webhooks:
    signature, timestamp window, event-id inbox in the same transaction as the state change; adapters for
    unsigned callbacks set `requiresStatusConfirmation` so the core confirms by query. Amount mismatches are held
    for review and grant nothing. Payout destinations are AES-256-GCM encrypted; payee, reviewer and approver
    must differ (code and DB constraints); funds move payable → PAYOUT_CLEARING on approval, → BANK on
    settlement, and back on failure via ledger reversal. A deterministic sandbox provider (opt-in, loudly logged)
    exercises every failure mode in tests. Real adapters wait for D-05 rather than being written against
    unverified API assumptions.

## Consequences

- Moving a module to its own service later is a schema move plus replacing in-process calls with an API or events.
- Engineers must write SQL; reviews must cover migrations as carefully as Kotlin.
- The MFA check relies on the OIDC `amr` claim. The identity provider must be configured to emit it, or platform
  roles will be unusable. This fails safe.
