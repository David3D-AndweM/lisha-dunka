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

15. **Held-royalty release (added 2026-12-12).** Approving a rights statement retires the currently approved
    version. *(Amended 2026-12-13: an open dispute is no longer resolved implicitly by approving another version; a
    reviewer adjudicates it explicitly, DISPUTED -> APPROVED (dismissed) or SUPERSEDED (upheld). See item 19.)* A finance operator proposes releasing a finalized run's
    hold using the recording's current rights resolved for the run's own pool, split exactly by basis points; a
    different controller approves (Dr ROYALTY_HELD / Cr ARTIST_PAYABLE). One live release per hold (DB index).
    Superseding a run reverses its approved releases in the same transaction as its accrual reversal; without this
    a correction would pay released holds twice (demonstrated by mutation test: 77,000 instead of 42,000).

16. **Outbox, discovery and library (added 2026-12-12).** Spring Modulith's JDBC event publication registry is the
    transactional outbox (table in `platform`, Flyway-managed); events are thin facts (`ReleasePublished(id)`)
    and consumers re-read current state, so redelivery and reordering converge. Search is a Postgres full-text
    projection with the `simple` configuration (no English stemming of Zambian-language names), rebuildable on
    demand; user input is reduced to letter/number tokens before `to_tsquery`. Charts count distinct
    listener-days of qualified streams under an append-only methodology approved by a product owner, exclude
    withdrawn recordings, rank deterministically and are stored as immutable snapshots. The OpenAPI contract is
    committed and a test fails on drift; tests declare files outside the project as Gradle inputs so cached
    results cannot hide failures.

17. **Web client (added 2026-12-12).** Next.js 16 App Router with a backend-for-frontend. OIDC code + PKCE (S256)
    with state and nonce runs server-side (`openid-client`); tokens live only in an iron-session encrypted,
    httpOnly, SameSite=Lax cookie. Browser mutations go through an allow-listed `/bff` proxy with a same-origin
    check, so a listener session can never reach finance, review or admin endpoints. The viewer territory is
    forwarded only from the trusted edge header. CSP is nonce-based for scripts and styles (no `unsafe-inline`),
    set in `src/proxy.ts`, which per Next.js guidance does nothing else; token refresh lives in route handlers.
    Fonts are vendored (OFL) so builds never depend on a third-party CDN. The API client is generated from the
    committed contract and CI fails on drift. Building the client exposed and fixed three contract defects: the
    server-side `Actor` leaked as a required query parameter, no schema declared required fields, and errors were
    undocumented. Tooling is pinned exactly; ESLint stays on 9.x because Next's lint plugins do not yet support
    ESLint 10 (re-evaluate when they do).
18. **Artist studio (added 2026-12-13).** Studio mutations are Server Actions, not new `/bff` routes: each action is
    one typed, validated function (Next.js rejects cross-origin invocations), so the listener allow-list stays
    narrow and nothing generic is exposed. Forms keep progressive enhancement but submit through a transition when
    JavaScript runs, so a refused submission keeps the artist's input (React resets uncontrolled fields after every
    form action) and the form clears only on success. Audio and artwork go straight from the browser to the
    quarantine bucket via presigned PUT; the bucket's CORS rule (`infra/storage/quarantine-bucket-cors.json`) admits
    only the web origin, and the CSP `connect-src` names only the CDN and upload origins. Next.js occasionally logs
    `failed to get redirect response` after an action redirect: its self-fetch optimisation failed and it fell back
    to a normal client redirect. Harmless; observed locally about once per 140 redirects.

19. **Review hardening (added 2026-12-13).** From independent security, database, Kotlin and TypeScript reviews:
    - *Edge trust.* Viewer territory and address are asserted by the CDN/WAF edge (and by the web BFF on its own API
      calls) and honoured only with a shared origin secret (`LISHA_EDGE_SECRET`, constant-time comparison; an optional
      `LISHA_EDGE_SECRET_PREVIOUS` is also accepted, never sent, so the secret rotates without downtime). This
      replaces trusting a header any client could send (TDS: client-reported territory is untrusted) and replaces
      `X-Forwarded-For`, whose safety depended on a network topology the repository does not define.
    - *Rate limiting* (TDS §7.1) uses Bucket4j token buckets in Redis, the TDS's store for ephemeral state. Network
      rules run before bearer-token decoding (junk-token floods count); account, client and sensitive-operation rules
      after. The first rejection stops evaluation and refunds tokens already taken, so a refused request cannot
      exhaust a shared network's allowance. Redis can never slow or stop the API: request threads take no locks,
      connections open asynchronously with a short connect timeout, and failures fail open (logged).
    - *Database guards.* The schema itself refuses two approved rights statements for one recording, a hold release
      in an impossible state, illegal status transitions, and rewrites of a proposal or a recorded decision.
    - *Concurrency.* Rights decisions serialize per recording; approval re-checks that rights are unchanged since the
      proposal; chart generation is per-territory transactional and serialized; search projection locks release then
      artist; hold-release decisions lock run then release (one global order, no deadlock).
    - *Disclosure.* Artists see allow-listed rejection reasons only; API validation messages are returned only when
      our own code raised them; `/v3/api-docs` is off by default.
    - *Paging.* Liked songs (keyset on like time and id) and playlists (keyset on dense position) are read a page at
      a time; edits answer with the first page only.

## Consequences

- Moving a module to its own service later is a schema move plus replacing in-process calls with an API or events.
- Engineers must write SQL; reviews must cover migrations as carefully as Kotlin.
- The MFA check relies on the OIDC `amr` claim. The identity provider must be configured to emit it, or platform
  roles will be unusable. This fails safe.
