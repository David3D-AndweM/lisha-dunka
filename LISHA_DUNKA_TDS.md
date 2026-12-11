# LISHA DUNKA
## Enterprise Software Architecture & Technical Design Specification

| Document control | Value |
|---|---|
| Status | Proposed baseline for architecture review |
| Product scope | Zambia-first music streaming and live-events platform |
| Intended audience | Product, engineering, security, finance, operations, legal and delivery partners |
| Source of truth | This document defines a proposed design; it does not assert that any component is already implemented |
| Review cadence | At each phase gate and whenever a material product, legal, security or scale assumption changes |

> **Decision standard:** This is an implementation-oriented baseline, not a claim of production readiness. Product, finance, rights, security and legal owners must approve the decisions marked **TBD** before the affected capability is launched. The design deliberately starts with a modular monolith; deployment complexity must be earned by operational need.

## 1. Executive summary

Lisha Dunka is a Zambia-based music platform. The initial product brings together listeners, artists, artist managers, promoters, event organisers and platform operators. It supports music and release management, streaming, playlists, likes, offline listening, discovery, artist earnings, promotions, events, ticketing and awards.

The recommended foundation is:

* **Web:** Next.js and React.
* **Mobile and desktop:** Flutter.
* **Backend:** Kotlin and Spring Boot, organized as a modular monolith.
* **System of record:** PostgreSQL.
* **Cache and ephemeral state:** Redis.
* **Media storage:** S3-compatible object storage, initially MinIO where operationally appropriate.
* **Media processing:** isolated workers using FFmpeg; workers do not run inside request-serving processes.
* **Delivery:** CDN in front of private object storage, with short-lived playback authorization.
* **Analytics:** asynchronous event pipeline first; add a separate analytical store when measured needs justify it.
* **Operations:** Docker, automated delivery, OpenTelemetry-compatible telemetry, tested backups and incident procedures.

The architectural priorities are, in order:

1. Correct identity, authorization and ownership boundaries.
2. Rights-aware catalogue and reliable media ingestion.
3. Playback that does not proxy audio bytes through the application API.
4. Financial correctness, auditable rights splits and an immutable double-entry ledger.
5. Trustworthy stream evidence before earnings, charts or awards rely on it.
6. Safe rollout of discovery, events and country-specific commercial capabilities.

The first release is not a microservice fleet or a global licensing network. It is a well-bounded product that can be operated safely in Zambia and evolved without rewriting its core domain.

## 2. Goals, non-goals and decision register

### 2.1 Goals

* Deliver a reliable music-listening experience on web and Flutter clients.
* Let verified artists and authorized representatives manage profiles, releases and artwork.
* Keep original and processed media private, validated and traceable.
* Provide playlists, likes, sharing, search, charts and event discovery.
* Establish auditable rights and financial records before paying royalties.
* Support payment-provider integration without coupling domain logic to a provider.
* Give platform operators least-privilege, audited tools for moderation and finance.
* Measure reliability, security, stream integrity and financial reconciliation.
* Provide an incremental route to regional expansion based on licensing, operations and demand.

### 2.2 Non-goals for the initial launch

* Distributing recordings to third-party streaming platforms.
* Claiming worldwide availability or worldwide music rights.
* Promising a fixed royalty rate per stream.
* Building a custom identity provider, DRM system, ad network or machine-learning platform.
* Starting with independently deployed services for every business domain.
* Treating client-reported play counts as verified streams or payable usage.
* Using likes, award votes, raw downloads or unverified plays as royalty events.

### 2.3 Decisions and launch gates

| ID | Decision / assumption | Initial recommendation | Owner and gate |
|---|---|---|---|
| D-01 | Product distribution scope | Lisha Dunka streams music within its own platform. Third-party distribution is out of scope. | Product and commercial owners confirm before catalogue contracts are finalized. |
| D-02 | Rights and licensing | Each release must have documented rights, permitted territories and effective dates before publication. | Rights/legal owner defines evidence and approval policy before public catalogue launch. |
| D-03 | Royalty policy | Pool-based Streamshare is a configurable commercial policy, not a fixed per-play rate. | Finance, product and legal approve revenue deductions, pool percentage, eligibility, periods and rounding before earnings are advertised. |
| D-04 | Stream qualification | Qualification is a versioned policy using server-verifiable evidence; exact thresholds are not hard-coded in this document. | Product, finance, fraud and legal approve policy and appeals before streams become payable. |
| D-05 | Initial payment rails | Select Zambia-capable providers after commercial, compliance, settlement and operational due diligence. | Finance and legal approve providers, KYC, fees, settlement and reconciliation before accepting money. |
| D-06 | Hosting and data residency | Hosting region, object-storage region and cross-border transfer rules remain open. | Security/legal review and data-flow assessment before production data is loaded. |
| D-07 | Availability targets | Targets below are proposed starting SLOs, not observed performance. | Engineering and product ratify after baseline load tests and operating model review. |
| D-08 | Offline playback | Encrypted, device-bound, expiry-controlled offline playback is the target; supported DRM/licensing mechanism remains to be selected. | Rights/legal and client engineering approve before enabling downloads. |
| D-09 | Ticketing settlement | Whether funds are held or settled by a payment provider/marketplace partner is not assumed. | Finance/legal review before ticket sales launch. |
| D-10 | Analytics technology | Begin with durable event delivery and bounded relational use; select Kafka/managed queue and ClickHouse only against traffic, retention and operational requirements. | Engineering decision record before scale-out. |

## 3. Users, product capabilities and domain ownership

People may hold multiple roles. Roles do not define separate account types. Authorization is evaluated for the requested action, resource, relationship and current status.

| Domain | Owns | Initial capabilities |
|---|---|---|
| Identity and Access | Accounts, sessions, organizations, memberships, role grants and consent | Sign-in, MFA for privileged users, account recovery, artist-manager delegation |
| Artist | Artist identities, profiles, verification and team relationships | Artist profile, manager access, public profile |
| Catalogue | Releases, tracks, contributors, artwork and publication state | Upload metadata, organize albums/EPs, review and publish |
| Rights | Ownership claims, splits, territories, licenses and disputes | Evidence, approval, takedown and rights holds |
| Media | Upload sessions, assets, processing jobs and renditions | Secure upload, validation, transcode and delivery origin |
| Playback | Entitlements, playback sessions, tokens and client playback policy | Authorize play, issue short-lived delivery access |
| Stream Integrity | Playback evidence, qualification decisions and risk cases | Idempotent event intake, review and versioned qualification |
| Listener Library | Follows, likes, playlists and library items | Create/edit playlists, like, follow and share |
| Discovery | Search projections, charts, recommendations and award campaigns | Top 20, trending, artist discovery, event recommendations |
| Monetization | Plans, subscriptions, advertising revenue inputs and entitlements | Monetization policy and revenue source records |
| Royalty | Periods, eligible pools, calculation runs and statements | Deterministic Streamshare calculations and artist statements |
| Finance | Double-entry ledger, payout instructions, settlements and reconciliation | Payables, payment attempts, reversals and finance controls |
| Events and Ticketing | Events, venues, inventory, reservations, tickets and check-ins | Event listing, ticket purchase and validation |
| Promotion | Campaigns, referrals, attribution and disclosure | Promoter campaigns and promotion measurement |
| Operations | Moderation, support cases, audit review and platform configuration | Account/content actions and audited configuration |

### 3.1 Initial bounded-context rules

* A module owns its domain behavior and is the only module permitted to mutate its owned tables.
* Modules communicate through typed application interfaces or versioned domain events, not by reaching into another module's repositories.
* Cross-domain read models are explicit projections. They do not become a back door for writes.
* A module may share a PostgreSQL cluster initially, but ownership boundaries remain enforced in code, migrations and tests.
* Money, rights, identity and media publication state are authoritative in their owning domains; caches and search indexes are rebuildable.
* Split into a separately deployed service only when independent scaling, fault isolation, security boundary or team ownership provides a measured benefit.

## 4. System architecture

### 4.1 Logical architecture

```mermaid
flowchart TB
    subgraph Clients
        WEB[Next.js web and operations portals]
        APP[Flutter mobile and desktop]
    end
    EDGE[DNS, WAF, CDN and TLS edge]
    IDP[OIDC identity provider]
    API[Versioned REST API]
    subgraph APPHOST[ Kotlin / Spring Boot modular monolith ]
        IAM[Identity and access]
        CAT[Artist, catalogue and rights]
        MED[Media and playback authorization]
        LIB[Library and discovery]
        EVT[Events and ticketing]
        FIN[Monetization, royalty and finance]
        OPS[Operations and administration]
        OUTBOX[Transactional outbox and event publishers]
    end
    PG[(PostgreSQL)]
    REDIS[(Redis)]
    OBJ[(Private S3-compatible object storage)]
    WORKER[Isolated media-processing workers]
    BUS[Durable queue / event transport]
    ANALYTICS[Analytics and reporting projection]
    PAY[Payment-provider adapters]
    CDN[Media CDN]
    WEB --> EDGE
    APP --> EDGE
    EDGE --> API
    WEB -. OIDC .-> IDP
    APP -. OIDC .-> IDP
    API -. token verification .-> IDP
    API --> APPHOST
    APPHOST --> PG
    APPHOST --> REDIS
    CAT --> OBJ
    MED --> OBJ
    OBJ --> WORKER
    WORKER --> OBJ
    APPHOST --> OUTBOX --> BUS
    BUS --> ANALYTICS
    BUS --> WORKER
    FIN --> PAY
    MED --> CDN
    CDN --> OBJ
    APP -. playback token .-> MED
    APP --> CDN
```

### 4.2 Request and data flow

1. Clients authenticate through an OpenID Connect provider. The API validates issuer, signature, audience, expiry and relevant authentication strength.
2. Client requests enter through TLS termination, WAF and rate controls. The API enforces authorization on every resource operation; client-side hiding is not security.
3. PostgreSQL commits authoritative business state. A transactional outbox row is written in the same transaction when a durable event must be published.
4. An outbox publisher delivers events to a durable transport with retries and idempotent consumers. Delivery is at-least-once; consumers must tolerate duplicates.
5. Uploads use short-lived, scoped upload authorization to private object storage. The API does not relay large media bodies.
6. Isolated workers validate and process media, then write immutable versioned renditions. Publication is a state transition after required review gates.
7. Playback API validates identity, entitlement, catalogue status, rights window, territory and device policy, then issues short-lived playback authorization. Audio bytes flow from CDN, not the Spring application.
8. Playback evidence is ingested separately from catalogue and financial transactions. Only policy-qualified, reviewed events flow into royalty calculations.
9. Financial calculations are reproducible snapshots. Ledger postings and payment settlement are separate, auditable transitions.

### 4.3 Deployment topology

**Initial production topology:** containerized API, separately scaled worker process, managed or operationally supported PostgreSQL, Redis for non-authoritative state, private object storage, CDN, identity provider and durable event transport. Use separate development, staging and production environments with distinct credentials and data.

The deployment environment, cloud vendor, region, database HA topology, CDN vendor and queue product are intentionally not selected here. Make these choices through a recorded decision after cost, data-residency, support, recovery and Zambia connectivity evaluation. Do not expose MinIO administration or raw object storage publicly. Do not assume Docker Compose alone provides production HA or recovery.

## 5. Backend and application architecture

### 5.1 Modular monolith layout

```text
backend/
  app/                 # HTTP composition, configuration and module wiring
  identity/
  artist/
  catalogue/
  rights/
  media/
  playback/
  stream-integrity/
  listener-library/
  discovery/
  monetization/
  royalty/
  finance/
  events/
  ticketing/
  promotion/
  operations/
  shared-kernel/       # only stable primitives; no shared domain model
```

Each module contains its domain model, use cases, persistence adapters, API/event contracts and tests. The shared kernel is deliberately small; it may contain identifiers, clock abstractions and currency types, but not a universal `User`, `Track` or `Transaction` object that all modules mutate.

### 5.2 Transaction and event rules

* Use PostgreSQL transactions for invariants within one bounded context.
* Do not attempt distributed transactions across providers or external services.
* Use an outbox for events that must not be lost after a database commit.
* Consumers persist an inbox/idempotency key before applying side effects.
* External calls use bounded timeouts, retry only safe/idempotent operations, and record provider references.
* Long-running media, payout and ticket workflows use explicit states and resumable jobs.
* Event schemas are versioned; additive evolution is preferred. Breaking changes require compatibility planning and consumer migration.
* Events are facts (`ReleasePublished`, `RoyaltyPeriodFinalized`), not remote commands disguised as messages.

## 6. Data architecture and PostgreSQL model

### 6.1 Platform-wide data rules

* PostgreSQL is authoritative for identities, catalogue, rights, orders, financial records and workflow state.
* Use UUID identifiers for externally referenced entities; never expose sequential database keys as authorization controls.
* Use UTC timestamps (`timestamptz`) and store the originating market/time zone separately when business meaning requires it.
* Use ISO 4217 currency codes. Posted monetary amounts use integer minor units per currency; calculations that require sub-minor precision use fixed-precision decimal arithmetic and a versioned rounding policy. Never use binary floating-point for money.
* Foreign keys, unique constraints, check constraints and appropriate indexes enforce invariants at the database boundary.
* Apply schema changes with reviewed, forward-compatible migrations. Destructive changes require staged expand/migrate/contract rollout and a recovery plan.
* Encrypt sensitive data at rest and in transit. Minimize and classify personal data; define retention and deletion behavior before launch.
* High-volume playback evidence belongs in a bounded event/analytics pipeline, not in unbounded transactional tables.

### 6.2 Core entities and ownership

| Entity / table family | Owner | Key relationships and constraints |
|---|---|---|
| `accounts`, `account_preferences`, `consents` | Identity | Account identity maps to OIDC subject; preferences and consent are separate from authorization. |
| `organizations`, `memberships`, `role_grants` | Identity | A person may belong to multiple organizations; grants are scoped, revocable and time-bounded where needed. |
| `artist_profiles`, `artist_memberships`, `artist_verifications` | Artist | Artist may be an individual or organization; manager access requires an active grant. |
| `releases`, `recordings`, `release_tracks`, `contributors`, `artwork_assets` | Catalogue | Release contains ordered track references; identifiers such as ISRC/UPC are optional until validated, unique when present and never fabricated. |
| `rights_claims`, `rights_parties`, `rights_splits`, `licenses`, `territory_rules`, `rights_disputes` | Rights | Rights apply to a work/recording and territory/time window; approved splits must be complete and sum to the policy-defined total before payable use. |
| `upload_sessions`, `media_assets`, `processing_jobs`, `renditions` | Media | Assets have checksums, storage keys, media type, scan result and lifecycle; renditions identify codec/bitrate and source version. |
| `publication_reviews`, `catalogue_status_history` | Catalogue / Operations | State transitions and reviewer identity are auditable; only eligible, approved media can be published. |
| `playback_sessions`, `playback_evidence`, `qualification_decisions` | Playback / Stream Integrity | Evidence records source, policy version, idempotency key and decision; raw evidence access is restricted and retention-limited. |
| `playlists`, `playlist_items`, `likes`, `follows`, `library_items` | Listener Library | Playlist ownership and visibility are explicit; item order is deterministic; unique constraints prevent duplicate follow/like rows. |
| `plans`, `subscriptions`, `entitlements`, `revenue_receipts` | Monetization | Provider event IDs are unique; entitlement state is derived from reconciled subscription state, not an unverified client callback. |
| `royalty_periods`, `revenue_pools`, `calculation_runs`, `stream_allocations`, `rights_allocations`, `statements` | Royalty | Finalized runs are immutable snapshots with policy, input and rights versions; corrections create a new run and compensating ledger entries. |
| `ledger_accounts`, `journal_transactions`, `journal_lines` | Finance | Each posted journal balances to zero per currency; posted lines are immutable; reversals are compensating entries. |
| `payout_beneficiaries`, `payout_batches`, `payout_attempts`, `provider_webhook_inbox`, `reconciliations` | Finance | Beneficiary verification and payout state are explicit; provider references and idempotency keys are unique. |
| `events`, `venues`, `ticket_types`, `inventory_reservations`, `orders`, `tickets`, `check_ins`, `refunds` | Events / Ticketing | Inventory reservation is atomic and expires; ticket identifiers are unique; check-in is single-use and auditable. |
| `campaigns`, `campaign_links`, `attributions` | Promotion | Sponsored or paid promotion is disclosed; attribution is not itself proof of a royalty-eligible stream. |
| `audit_events`, `outbox_events`, `inbox_events` | Operations / Platform | Append-only audit and event records with actor, action, resource, time, correlation and outcome; secrets and unnecessary personal data are excluded. |

### 6.3 Entity relationship sketch

```mermaid
erDiagram
    ACCOUNT ||--o{ MEMBERSHIP : has
    ORGANIZATION ||--o{ MEMBERSHIP : includes
    ARTIST_PROFILE ||--o{ ARTIST_MEMBERSHIP : authorizes
    ACCOUNT ||--o{ ARTIST_MEMBERSHIP : receives
    ARTIST_PROFILE ||--o{ RELEASE : owns
    RELEASE ||--|{ RELEASE_TRACK : contains
    RECORDING ||--o{ RELEASE_TRACK : appears_as
    RECORDING ||--o{ RIGHTS_CLAIM : governed_by
    RIGHTS_CLAIM ||--|{ RIGHTS_SPLIT : allocates
    RECORDING ||--o{ MEDIA_ASSET : has
    MEDIA_ASSET ||--o{ RENDITION : produces
    ACCOUNT ||--o{ PLAYLIST : owns
    PLAYLIST ||--o{ PLAYLIST_ITEM : contains
    PLAYBACK_SESSION ||--o{ QUALIFICATION_DECISION : evaluated_by
    ROYALTY_PERIOD ||--o{ CALCULATION_RUN : calculates
    CALCULATION_RUN ||--o{ RIGHTS_ALLOCATION : produces
    JOURNAL_TRANSACTION ||--|{ JOURNAL_LINE : contains
    PAYOUT_BATCH ||--o{ PAYOUT_ATTEMPT : submits
    EVENT ||--o{ TICKET_TYPE : offers
    TICKET_TYPE ||--o{ INVENTORY_RESERVATION : reserves
    ORDER ||--o{ TICKET : issues
```

### 6.4 Critical invariants

1. A release cannot be playable unless publication status, media processing, rights approval, territory and time window all permit playback.
2. A rights split cannot be used for a payable calculation unless its scope, effective period, territory and approval state match the calculation inputs.
3. A royalty calculation is reproducible from immutable input snapshots and versioned policy.
4. A posted journal transaction balances per currency. No application update or admin action edits posted lines.
5. A payment callback cannot create a second payment, subscription or ticket effect when delivered repeatedly.
6. Ticket inventory cannot be oversold under concurrent reservation attempts.
7. Authorization is checked against the target resource and current relationship on every request.
8. Search indexes, caches, charts and analytics are projections; loss of a projection must not lose authoritative business state.

## 7. API architecture and endpoint contract

### 7.1 Conventions

* Public API prefix: `/api/v1`; internal operations endpoints are separately protected and not exposed to clients.
* REST/JSON over HTTPS. Publish an OpenAPI contract and generate or validate client models where practical.
* Use OAuth 2.0 / OpenID Connect bearer tokens. Validate issuer, audience, expiry, signature and required scopes.
* Use opaque identifiers, pagination cursors for growing collections, filtering allowlists and bounded page sizes.
* Use a consistent error envelope: `code`, safe `message`, optional field-level `details`, `requestId`. Never return stack traces or provider secrets.
* Require an `Idempotency-Key` for money-moving, reservation, order and other retryable mutation operations. Scope key uniqueness to actor and operation; persist result and request fingerprint.
* Use `ETag`/`If-Match` or version fields for updates where concurrent edits could overwrite state.
* Rate-limit by account, IP/network, client and sensitive operation; publish `Retry-After` on throttling.
* Validate all input server-side. Treat client-reported identity, role, territory, price and stream duration as untrusted.

### 7.2 Initial endpoint inventory

| Method and path | Owner | Authorization and behavior |
|---|---|---|
| `GET /api/v1/me` | Identity | Authenticated account and effective profile summary. |
| `GET /api/v1/artists/{artistId}` | Artist | Public profile subject to visibility and moderation. |
| `POST /api/v1/artists/{artistId}/members` | Artist / Identity | Artist owner/admin; grants least-privilege, scoped, revocable access. |
| `POST /api/v1/releases` | Catalogue | Authorized artist member; creates a draft only. |
| `POST /api/v1/releases/{releaseId}/upload-sessions` | Media | Authorized release editor; returns scoped, short-lived upload instructions. |
| `POST /api/v1/releases/{releaseId}/submit-review` | Catalogue / Rights | Requires complete metadata, rights evidence and successful media checks. |
| `POST /api/v1/releases/{releaseId}/publish` | Catalogue | Authorized reviewer/publisher after all required gates; idempotent state transition. |
| `GET /api/v1/search?q=...` | Discovery | Public or authenticated, bounded query and pagination. |
| `POST /api/v1/playback-sessions` | Playback | Authenticated; verifies entitlement, rights, territory, status and device policy; returns a short-lived playback grant, not audio bytes. |
| `POST /api/v1/playback-sessions/{sessionId}/evidence` | Stream Integrity | Authenticated playback session; idempotent evidence ingestion and asynchronous qualification. |
| `GET /api/v1/me/library` | Listener Library | Authenticated account's library only. |
| `POST /api/v1/playlists` | Listener Library | Creates owner-controlled playlist with visibility policy. |
| `POST /api/v1/playlists/{playlistId}/items` | Listener Library | Owner/editor; validates track availability and stable ordering. |
| `GET /api/v1/charts/{chartId}` | Discovery | Public, returns chart scope, period, generated time and methodology version. |
| `GET /api/v1/me/royalty-statements` | Royalty | Authorized payee; finalized statements only, with period, currency and status. |
| `GET /api/v1/me/ledger-activity` | Finance | Authorized beneficiary; read-only, scoped financial history; never an editable balance field. |
| `POST /api/v1/me/payout-requests` | Finance | Verified payee, configured payout method, thresholds and risk checks; idempotent. |
| `POST /api/v1/events` | Events | Verified event-organizer permission; creates draft event. |
| `POST /api/v1/events/{eventId}/reservations` | Ticketing | Atomically reserves inventory for a bounded duration; idempotent. |
| `POST /api/v1/orders` | Ticketing / Finance | Converts valid reservation into payment workflow; no client-supplied trusted total. |
| `POST /api/v1/webhooks/{provider}` | Provider adapter | Signature-verified, replay-protected, inbox-idempotent provider callback. |
| `POST /api/v1/awards/{campaignId}/votes` | Discovery | Eligible account, open campaign, one valid vote per published rule; abuse controls and audit. |

### 7.3 Example contracts

**Create playback session**

```http
POST /api/v1/playback-sessions
Authorization: Bearer <access-token>
Content-Type: application/json
Idempotency-Key: <client-generated-unique-key>
```

```json
{
  "recordingId": "uuid",
  "deviceId": "registered-device-id",
  "requestedQuality": "standard"
}
```

Successful response contains `playbackSessionId`, `playbackGrant`, `expiresAt`, and the selected rendition metadata. It must not expose storage credentials or permanent object URLs. Denial returns a stable reason code that does not reveal sensitive rights or fraud rules.

**Create inventory reservation**

```http
POST /api/v1/events/{eventId}/reservations
Authorization: Bearer <access-token>
Idempotency-Key: <unique-key>
```

```json
{
  "ticketTypeId": "uuid",
  "quantity": 2
}
```

The response contains a server-calculated total, currency, reservation expiry and reservation identifier. A reservation is not a paid ticket; inventory is released on expiry or terminal payment failure.

### 7.4 Error behavior

Use documented domain errors, including `UNAUTHENTICATED`, `FORBIDDEN`, `NOT_FOUND`, `VALIDATION_FAILED`, `CONFLICT`, `IDEMPOTENCY_KEY_REUSED`, `ENTITLEMENT_REQUIRED`, `NOT_AVAILABLE_IN_TERRITORY`, `RESERVATION_EXPIRED`, `RATE_LIMITED` and `DEPENDENCY_UNAVAILABLE`. Distinguish retryable from terminal failures. Include a correlation ID in every response and log.

## 8. Authentication, authorization and administration

* Adopt a standards-compliant OpenID Connect provider; evaluate managed or self-hosted options against availability, recovery, MFA, audit export and operational skills.
* Prefer authorization code with PKCE for web/mobile public clients. Do not embed client secrets in browser or mobile binaries.
* Require MFA for platform administration, finance operations and other privileged roles. Define session revocation and account recovery controls.
* Model roles as grants to a subject within an organization/resource scope. Enforce both role and relationship: an artist manager's role only applies to artists who granted access.
* Apply deny-by-default authorization at the service/use-case boundary, not only in controllers or user interfaces.
* Separate platform administration, content moderation, finance approval and payout execution. Enforce dual control for high-risk financial actions.
* Prohibit direct database edits for routine operations. Provide audited, permissioned workflows with reason codes and, where required, a second approver.
* Audit authentication changes, role grants, rights changes, publication/takedown, financial adjustments, payout actions, award administration and privileged configuration.
* Keep audit records append-only, access-controlled and free of access tokens, passwords, full card data or unnecessary sensitive payloads.

## 9. Media ingestion, processing and delivery

### 9.1 Ingestion lifecycle

```text
DRAFT -> UPLOAD_AUTHORIZED -> UPLOADED -> VALIDATING -> PROCESSING
      -> RIGHTS_REVIEW -> READY_FOR_PUBLICATION -> PUBLISHED
      -> SUSPENDED / TAKEDOWN / REJECTED
```

States and transitions are explicit and auditable. Retryable worker failure does not silently mark an asset valid or publishable.

1. Artist creates a draft release and supplies metadata, contributor information and rights evidence.
2. API issues a short-lived upload authorization scoped to one object key, content length and expected media type.
3. Upload is private and quarantined. Enforce size limits, extension/MIME/signature checks, checksum verification and malware scanning.
4. An isolated worker probes actual media content and runs controlled FFmpeg commands with resource limits, patched images and no unnecessary network access.
5. Generate approved streaming renditions and artwork derivatives. Record source checksum, tool/version, parameters and output checksums.
6. Validate duration, codec, sample rate, loudness policy and rendition integrity. Quarantine failures; surface actionable errors.
7. Rights and moderation gates must pass before publication.
8. Publish catalog metadata and emit a versioned event. CDN delivery uses origin access controls and cache invalidation/versioning for removals.

### 9.2 Playback and offline policy

* Backend authorization checks account state, subscription/entitlement, recording publication, rights scope, territory, time window, device policy and any account restrictions.
* Playback grant is short-lived, scoped to recording/rendition/session and revocable where practical.
* CDN serves media; API does not proxy audio. CDN access logs and application playback evidence are correlated with opaque IDs, not raw credentials.
* Use adaptive bitrate where supported and appropriate to device/network; expose user-controlled data-saver quality.
* Offline media must be encrypted at rest on device, bound to an authorized account/device, expire or revalidate against entitlement, and be removed on logout/revocation where feasible. Offline capability must not bypass rights expiry.
* User-facing sharing links identify the catalog item; they do not share permanent signed media URLs.
* Takedown, rights expiry or security incident must have a documented cache purge and playback revocation path.

## 10. Stream integrity, Streamshare and royalty accounting

### 10.1 Stream evidence and qualification

Client telemetry is evidence, not truth. Capture only data necessary to evaluate a playback session, such as session ID, recording ID, server-issued grant ID, event timestamps, app version, coarse network/territory signal and server/CDN corroboration where lawfully available. Avoid invasive fingerprinting; define a privacy-reviewed retention period.

Qualification is a deterministic, versioned decision:

```text
eligible(session, policy_version) =
    valid_server_authorized_session
    AND release_and_rights_were_eligible
    AND minimum_policy_playback_evidence_is_met
    AND session_is_not_duplicate_or_invalid
    AND no_finalized_fraud_exclusion_applies
```

The concrete duration/threshold, replay treatment, subscription treatment, advertising allocation and fraud review rules are **commercial policy decisions** and must be documented before launch. Do not silently change a past period's policy. High-volume activity alone is not evidence of fraud; use review queues, explainable signals, appeal paths and reversible provisional decisions.

### 10.2 Streamshare model

Calculate separately for an explicitly defined pool dimension, such as accounting period, market/territory, currency, plan/revenue source and rights category, where contract and data support it.

For pool `p`:

```text
net_eligible_revenue_p
  = collected_and_reconciled_revenue_p
  - approved_refunds_chargebacks_taxes_fees_and_other_contractual_deductions_p

royalty_pool_p
  = net_eligible_revenue_p * approved_royalty_allocation_rate_p

share(holder, p)
  = eligible_weighted_streams(holder, p) / total_eligible_weighted_streams(p)

gross_allocation(holder, p)
  = royalty_pool_p * share(holder, p)

payable(holder, p)
  = gross_allocation(holder, p) * applicable_approved_rights_split
    - lawful_and_contractual_withholdings
```

Pool dimensions, allocation percentage, eligibility policy, rights snapshot, source revenue, deductions, FX rates (if any), rounding and residual treatment must be versioned and reviewable. If distinct markets/currencies cannot be fairly pooled, do not combine them merely for implementation convenience.

Calculation pipeline:

1. Close and reconcile the revenue inputs for the period.
2. Freeze the stream qualification dataset and fraud-review decisions for the run.
3. Resolve rights ownership for the matching territory and effective dates; block unresolved/disputed rights according to approved policy.
4. Calculate pool-level stream shares with fixed-precision decimal arithmetic.
5. Apply approved rights splits, deductions, thresholds and rounding policy.
6. Validate pool conservation: allocations plus explicit residual/holdback equal the defined distributable amount.
7. Produce a deterministic calculation artifact with input versions, row counts, checksums and operator approvals.
8. Create immutable statements and balanced ledger journals in a single controlled finalization workflow.
9. Re-run corrections as a new calculation and compensating ledger transactions; never overwrite a finalized statement or posted journal.

Royalties are liabilities, not cash held in an artist "balance" column. Displayed earnings are derived from ledger-backed statements and payout status. A published statement must show period, currency, gross allocation, rights split, adjustments, withholding, payable amount and policy/version references in understandable language.

### 10.3 Double-entry ledger

* Model accounts, immutable journal transactions and journal lines.
* A posted journal has at least two lines and debits equal credits for each currency.
* Use integer minor units for posted amounts; calculation precision and currency-specific rounding are separate concerns.
* Transaction lifecycle: `DRAFT -> VALIDATED -> POSTED`; posted entries cannot be edited or deleted.
* Correct errors by a linked reversal and replacement transaction with actor, reason, approval and source reference.
* Every journal has a unique business reference and idempotency key.
* Reconcile ledger totals against payment-provider settlement reports, bank statements, subscription receipts and payout confirmations.
* Separate royalty accrual, artist payable, platform revenue, payment clearing, refund/chargeback and cash/bank accounts.
* Enforce least privilege; calculation authors cannot unilaterally approve and release their own high-risk payout batch.

### 10.4 Payout integration

Use provider adapters with stable domain operations (`createPayout`, `getPayoutStatus`, `verifyWebhook`, `reconcileSettlement`) and provider-specific payloads isolated at adapter boundaries. Store provider references, request/response hashes and safe operational metadata; never store payment credentials or secrets in logs.

Payout state is explicit (`REQUESTED`, `REVIEWED`, `SUBMITTED`, `SETTLED`, `FAILED`, `REVERSED`). Webhooks are signature-verified, timestamp/replay checked, deduplicated and reconciled with provider reports. A timeout is an unknown outcome, not proof of failure; query provider state before retrying a payout.

## 11. Discovery, charts, recommendations and awards

### 11.1 Initial algorithms

Start with explainable rules and verified inputs; introduce machine learning only when data quality, consent, evaluation and operational ownership are established.

* **Search:** indexed public catalogue fields with moderation/publication filters; index is a rebuildable projection.
* **Trending:** recent qualified engagement with recency decay and minimum-volume thresholds. Publish market, genre and time-window definitions.
* **Top 20:** deterministic ranking from qualified, deduplicated signals over a documented window. Apply anti-manipulation review and disclose methodology.
* **Artist discovery:** rotation constraints and emerging-artist surfaces may improve exposure, but must be explicit product policy rather than hidden ranking bias.
* **Recommendations:** initial candidate sources may combine follows, likes, listening history and editorial picks. Respect consent, blocks, territory and availability; provide feedback controls.
* **Event recommendation:** location, declared interests and event metadata, with user-controlled location permission. Do not infer precise location when coarse location is sufficient.
* **Awards:** separate campaign eligibility and votes from streams/likes. Enforce campaign window, one-vote policy where approved, identity/abuse controls, immutable vote audit and controlled result publication.

### 11.2 Quality and fairness controls

Record algorithm and feature versions for every published chart/recommendation batch. Monitor data coverage, suspicious concentration, new-release exposure, market/genre representation and user feedback. Provide editorial override only through an audited, time-bounded workflow with stated reason. Never represent a paid placement as an organic recommendation; label promotion clearly.

## 12. Payments, subscriptions, events and ticketing

### 12.1 Monetization and subscription

Subscription entitlement is derived from reconciled provider state and explicit grace/cancellation policy. Provider callbacks are not trusted until signature verification and deduplication. Reconcile receipts, refunds, chargebacks and expiry regularly. Plans, pricing, tax treatment and currency are country-aware configuration with effective dates; changing a plan must not rewrite prior receipts.

### 12.2 Ticket inventory and purchase

* Inventory reservation is an atomic conditional update or equivalent transaction with expiry and bounded quantity.
* Payment authorization and order creation are a saga, not one database transaction spanning a provider.
* Reservation expiry releases stock exactly once. Payment arriving after expiry follows explicit refund/manual-review policy.
* Ticket issuance occurs only after confirmed payment/settlement state required by the provider contract.
* QR codes contain opaque, non-sequential identifiers; validation is online-authoritative where connectivity allows and has an approved offline venue procedure if needed.
* Check-in is single-use; replay/conflict creates an auditable event.
* Refunds, chargebacks, organizer settlement and service fees are represented in the ledger and reconciled.
* Load-test popular sales, provider timeout, duplicate callback, expiry race, refund and check-in replay scenarios before public sale.

## 13. Security, privacy and compliance

### 13.1 Security baseline

* Threat-model identity, upload processing, playback authorization, payout, ticket purchase, admin console and third-party webhooks.
* Use TLS for all network traffic; encrypt disks, backups and sensitive object storage. Rotate keys and secrets using an approved secret manager.
* Keep production secrets out of source, images, CI logs and developer machines. Restrict CI credentials to least privilege and short lifetime.
* Validate and normalize all input; use parameterized database access; protect against CSRF where cookie authentication is used, XSS, SSRF, request smuggling and insecure direct object references.
* Apply rate and resource limits to sign-in, upload, playback token, voting, reservation and payout operations.
* Pin and scan dependencies and container images; produce software bills of materials where feasible; patch critical vulnerabilities under a defined SLA.
* Run media conversion in a constrained sandbox with CPU, memory, process and time limits.
* Restrict administrative interfaces by strong authentication, role, network policy where appropriate, and immutable audit.
* Use redacted structured logs. Never log passwords, tokens, full payment credentials, private signed URLs or unredacted sensitive documents.
* Define vulnerability intake, incident response, evidence preservation and breach escalation before public launch.

### 13.2 Privacy and compliance

Classify personal, financial, identity-verification, location, playback and rights-evidence data. Document purpose, legal basis, access, retention, deletion, export and processor relationships. Obtain Zambia-specific legal advice on applicable data-protection, consumer, copyright, payments, tax, advertising and event obligations; evaluate other jurisdictions before expansion. This document is not legal advice and does not certify compliance.

### 13.3 Abuse and moderation

Provide reporting and takedown intake, evidence preservation, status communication, appeal and restoration paths. Do not let a single automated fraud score permanently remove content or earnings. Separate suspected, held, disputed and adjudicated states and restrict access to case evidence.

## 14. Reliability, observability and operational readiness

### 14.1 Proposed initial SLOs

Targets are hypotheses to validate with workload tests, hosting topology and product expectations.

| Indicator | Proposed initial objective |
|---|---|
| Core API monthly availability | 99.9% |
| Playback authorization latency | p95 < 300 ms, excluding identity-provider and client-network delay |
| Playback start | p95 < 2 seconds on defined test networks/devices; segment network conditions separately |
| Financial journal integrity | 100% of posted journals balance per currency |
| Payment reconciliation | 100% of settled provider transactions matched or explicitly in an investigated exception state |
| Backup restore validation | Every scheduled restore exercise meets approved recovery objectives |
| Critical security audit events | 100% emitted and retained according to the approved audit policy |

An SLO is not a dashboard wish: assign an owner, measurement query, alert thresholds, error budget and response action.

### 14.2 Telemetry

Use OpenTelemetry-compatible traces, metrics and structured logs with correlation/request IDs. Capture domain-level indicators such as upload queue age, processing failure rate, playback authorization denials by safe reason code, CDN start failures, outbox lag, duplicate event rate, unqualified/held stream counts, royalty run reconciliation, payout aging, ticket reservation expiry and webhook failure.

Do not put user IDs, email addresses, tokens, full URLs or unbounded labels in metric dimensions. Define dashboards and actionable alerts with runbooks; avoid alerting on non-actionable noise.

### 14.3 Backup, recovery and continuity

* Define RPO/RTO per domain and have owners approve them; do not claim a recovery objective without an architecture and test.
* Enable PostgreSQL point-in-time recovery and encrypted, access-controlled backups.
* Version and protect object storage; define replication and deletion propagation for originals, renditions and rights evidence.
* Back up identity configuration, infrastructure definitions, signing/key metadata recovery procedures and operational configuration.
* Test restoration into an isolated environment, verify checksums and reconcile representative catalogue and ledger records.
* Document dependency failure behavior for identity provider, CDN, storage, event transport, payment provider and email/SMS provider.
* Financial records and audit evidence require stronger retention, access and recovery controls than rebuildable recommendations or caches.

## 15. CI/CD, testing and engineering standards

### 15.1 Delivery pipeline

Every change should pass formatting/static analysis, unit tests, module-boundary checks, integration tests, dependency/image scanning and build reproducibility checks. Produce immutable artifacts once and promote the same artifact through environments. Require reviewed migrations, staged rollout/rollback notes and approval for production. Protect main branch and production secrets; log deployment identity and outcome.

### 15.2 Test strategy

| Level | Required coverage |
|---|---|
| Unit | Rights and entitlement decisions, rounding, Streamshare allocation, state machines, authorization policies and idempotency behavior. |
| Property/invariant | Journal balance, pool conservation, rights split completeness, reservation inventory non-negativity and repeated-event idempotency. |
| Integration | PostgreSQL migrations/constraints, Redis behavior, object storage policies, outbox/inbox, OIDC claims, payment adapters and webhook signatures. |
| Contract | OpenAPI compatibility, provider webhook fixtures and versioned event schemas. |
| End-to-end | Artist upload-to-publication, listener playback, playlist, statement viewing, payout request, ticket sale/refund and check-in. |
| Security | Access-control negative tests, upload abuse, dependency/image scans, secrets detection and periodic independent assessment. |
| Performance | API concurrency, playback authorization, event ingestion, chart generation, upload worker throughput and ticket inventory contention. |
| Resilience | Duplicate/reordered events, provider timeouts, queue outage, worker crash, DB failover, backup restore and CDN/object-storage failure. |

Financial, authorization, rights and inventory invariants are release-blocking. Tests must include negative cases and concurrent execution, not only happy paths.

### 15.3 Code and data standards

* Kotlin null-safety and explicit domain types for identifiers, money, currency, rights status and state.
* No business logic in controllers, ORM callbacks or client code.
* No floating-point money, mutable posted journals or trusted client-side role checks.
* Require migration review, API compatibility review and event schema evolution review.
* Document externally observable behavior and policy versions; document code comments only where reasoning is non-obvious.
* Use feature flags for reversible product rollout, not as permanent authorization controls.

## 16. Performance and scale strategy

Scale from measured bottlenecks. The first capacity model must use expected active users, concurrent streams, bitrate, average session length, upload volume, event rate, ticket burst and geographic network profiles. CDN egress and media storage, not API CPU alone, will dominate some workloads.

1. Keep media bytes off application servers and use CDN caching with private-origin controls.
2. Add indexes based on query plans; cap and observe expensive queries.
3. Cache only reconstructable data with explicit TTL and invalidation semantics; never make Redis the sole source of financial or rights state.
4. Publish analytics asynchronously and use separate analytical storage when relational workload or retention warrants it.
5. Partition high-volume evidence/event data only after workload evidence and retention requirements are understood.
6. Add read replicas or regional delivery only after consistency, failover and rights behavior are defined.
7. Extract media processing, event ingestion, analytics or ticketing when scaling/isolation/ownership data justifies service boundaries.
8. Introduce Kubernetes only when deployment count, autoscaling, reliability requirements and team operational maturity justify its cost.

Capacity exercises must include low-bandwidth mobile networks, CDN cache miss, upload retry, event bursts and one-market payment-provider degradation.

## 17. Implementation milestones and acceptance gates

Milestones are ordered by dependency, not calendar promise. Product owners should prioritize a smaller launch over unreviewed financial or rights features.

### M0 — Decisions and foundations

* Approve product scope, rights model, initial territories, payment rails, privacy classification and operational ownership.
* Create architecture decision records for hosting, identity, queue, CDN/storage and provider integrations.
* Establish repositories, CI, environments, migration policy, threat model and baseline observability.
* **Exit:** accountable owners exist for rights, finance, security, incident response and data protection.

### M1 — Identity, catalogue and media

* Implement OIDC integration, resource-scoped grants, artist profiles, release drafts, rights evidence and audited review.
* Implement private uploads, scanning, isolated processing, renditions, CDN delivery and takedown flow.
* **Exit:** unauthorized users cannot edit/review/publish another artist's release; invalid assets cannot be published; restoration and access logs verified.

### M2 — Listener playback and library

* Implement search/catalogue reads, playback authorization, playlists, likes, follows and data-saver playback.
* Add playback evidence ingestion, deduplication and initial stream-integrity review tooling.
* **Exit:** audio never traverses API servers; rights/territory/entitlement checks are tested; a duplicate or forged client event cannot create duplicate qualified usage.

### M3 — Commercial and financial controls

* Approve revenue policy, stream qualification, rights splits, payout requirements and accounting mapping.
* Implement revenue reconciliation, deterministic royalty runs, immutable statements, balanced double-entry ledger and payout adapter in a non-production environment.
* **Exit:** finance can reproduce a calculation from frozen inputs; all journals balance; provider duplicate/timeout/reversal cases reconcile; dual control is demonstrated.

### M4 — Discovery and community

* Release search improvements, trending, Top 20, emerging-artist surfaces, event recommendations and controlled awards.
* **Exit:** published methodology/policy versions, abuse controls, audit trail and rollback process exist.

### M5 — Events and expansion

* Implement organizer workflows, inventory reservation, payment, ticket issuance, check-in, refund and settlement.
* Expand only after territory-specific rights, pricing, privacy, payment and support readiness review.
* **Exit:** concurrency and provider failure tests pass; financial reconciliation and event-day operating procedures are approved.

## 18. Principal risks and mitigations

| Risk | Consequence | Required mitigation / signal |
|---|---|---|
| Rights ownership or territory is inaccurate | Copyright exposure, takedowns, incorrect earnings | Evidence-based approval, territory/time constraints, dispute holds, audit and takedown runbook. |
| Stream policy is opaque or mutable | Artist disputes, financial liability, loss of trust | Versioned policy, reproducible calculation, statements, review/appeals and immutable history. |
| Fake or duplicated playback inflates payouts/charts | Financial loss and manipulation | Server-issued grants, idempotent evidence, multi-signal review and delayed finalization. |
| Provider webhook/timeout ambiguity | Duplicate charges/payouts or untracked money | Idempotency, inbox, provider status queries, settlement reconciliation and exception queues. |
| Broad admin access | Fraud, privacy breach or untraceable edits | Least privilege, separation of duties, MFA, audited workflows and alerting. |
| Media parser or upload abuse | Remote code execution, malware or storage exhaustion | Quarantine, strict limits, isolated workers, patching and resource controls. |
| Premature microservices or infrastructure | Slow delivery and high operating burden | Modular monolith, explicit extraction criteria, measured capacity and ownership. |
| Weak network conditions | High abandonment and data cost | CDN, adaptive quality, data saver, resilient retries and regional network testing. |
| Unclear funds custody/ticketing model | Regulatory and customer liability | Legal/finance decision gate before collecting or settling customer funds. |
| Data retention/residency not assessed | Regulatory, privacy and operational exposure | Data-flow inventory, legal assessment, retention policy and vendor due diligence. |

## 19. Open decisions requiring named owners

Before production financial or public distribution features, maintain an Architecture Decision Record for each:

1. Whether Lisha Dunka will ever distribute to third-party platforms, and under what rights/contract model.
2. Rights evidence, review authority, dispute/takedown handling and territorial licensing policy.
3. Revenue pool dimensions, deductions, allocation rate, statement policy, rounding and unclaimed/held royalties.
4. Stream qualification threshold, fraud review/appeal, offline-play accounting and policy effective dates.
5. Zambia payment providers, KYC/beneficiary controls, payout minimums, fees, taxes and reconciliation cadence.
6. Subscription, advertising and promotion commercial model and required disclosures.
7. Hosting region, data residency, processor list, recovery objectives and incident/breach escalation.
8. Offline media protection mechanism and supported devices.
9. Event ticket funds flow, organizer verification, refunds and settlement responsibility.
10. Initial operating hours, customer support, moderation staffing and incident on-call ownership.

## 20. Definition of architecture-ready

This specification is ready to guide implementation only when:

* Product scope and non-goals are accepted by the product owner.
* Rights, stream qualification, royalty and payout policies have named business owners and approval paths.
* The threat model and personal-data inventory are reviewed by security/privacy owners.
* Initial hosting, identity, storage/CDN, queue and payment decisions are recorded with cost and recovery implications.
* API contracts and core schema migrations have been reviewed by the owning engineers.
* Critical invariants have automated tests and operational monitoring.
* Staging can demonstrate upload-to-playback, rights denial, duplicate event handling, royalty calculation, ledger balancing, reconciliation and recovery.
* Production launch has an incident process, support workflow, rollback plan and verified restore evidence.

Architecture is not complete because diagrams exist. It is complete when business policy, implementation invariants, operational ownership and evidence of correct behavior align.

## 21. Architecture closure: policy, invariant, owner and evidence

This section makes the architecture-ready statement executable. A capability is not launch-ready because its code merged or a happy-path demo passed. For every applicable control below, the release record must link the approved policy, the enforcing implementation, the accountable operational owner and retained evidence.

### 21.1 Policy baseline

The following are proposed platform policies. They establish safe default behavior; they do not choose commercial rates or replace legal review.

| Policy ID | Baseline policy | Required approval / configurable decision |
|---|---|---|
| BP-01 Catalogue publication | A recording is not publicly playable until media validation, required moderation and rights approval have passed for the requested territory and date. | Rights owner approves acceptable evidence, reviewer authority and territory rules. |
| BP-02 Rights uncertainty | Missing, disputed, expired or contradictory rights data prevents publication or places affected earnings on hold; it does not default to the uploader owning all rights. | Rights and legal owners define dispute notice, evidence, appeal and resolution timelines. |
| BP-03 Playback eligibility | Only a server-authorized session for an available recording and valid entitlement can generate candidate stream evidence. Likes, shares, raw downloads and client-submitted play counts are not payable usage. | Product and rights owners approve entitlement and territory behavior, including offline use. |
| BP-04 Stream qualification | Qualification uses a versioned policy and evidence corroborated by the platform. Policy changes are prospective and an accounting period records the policy version used. | Product, finance, fraud and legal owners approve threshold, replay treatment, evidence retention and appeal rules before any payable calculation. |
| BP-05 Royalty pool | Only collected and reconciled revenue, less explicitly approved deductions, may fund a pool. Pool scope, eligible usage and rights must be consistently defined. Unapproved cross-currency or cross-territory pooling is prohibited. | Finance, product and legal approve pool dimensions, allocation percentage, deductions, FX and residual/holdback policy. |
| BP-06 Royalty correction | A finalized calculation or statement is never silently edited. Corrections produce a traceable recalculation and compensating ledger entries. | Finance approves correction, approval and artist-notification procedures. |
| BP-07 Financial posting | No displayed payable amount or payout is authoritative unless supported by a posted, balanced journal and reconciled source records. | Finance approves chart of accounts, close cadence, materiality and reconciliation tolerances. |
| BP-08 Payout | Pay only a verified beneficiary through an approved provider and controlled payout workflow. Provider timeout is an unknown state; do not blindly retry. | Finance/legal approve KYC, payout thresholds, tax treatment, fees, dual-control limits and provider contracts. |
| BP-09 Privileged access | Access is deny-by-default, scoped to a resource, least-privilege and revocable. Privileged finance and administrative actions require stronger authentication and audit. | Security and business owners approve role catalogue, MFA policy and dual-control thresholds. |
| BP-10 Ticket sale | Inventory is reserved atomically; a reservation is not a ticket. Issue a valid ticket only after the configured payment confirmation. | Finance/legal approve seller-of-record, fund custody, refund, settlement and offline venue check-in policies. |
| BP-11 Awards and charts | Rankings and votes use a published, versioned methodology and qualified inputs. Paid promotion is disclosed. Suspected manipulation is reviewable and appealable. | Product approves eligibility, time windows, vote limits, editorial intervention and appeals. |
| BP-12 Personal data | Collect the minimum data needed for a documented purpose, restrict access, set retention/deletion rules and assess vendors and cross-border transfer before production use. | Privacy/legal owner approves data inventory, lawful basis, retention and jurisdiction-specific obligations. |

No system should infer the unapproved values in the final column. Until the relevant policy is approved and versioned, the dependent financial or public capability remains disabled or operates in a clearly non-financial, non-public test mode.

### 21.2 Enforceable invariant catalogue

Each invariant must be enforced at the authoritative boundary, tested independently of the user interface and observable in production. A log message alone is not enforcement.

| Invariant | Required implementation control | Failure behavior |
|---|---|---|
| INV-01 Resource authorization | Check actor, action, target resource, active grant and resource state in the application use case; constrain data access to the authorized resource. | Deny without revealing whether another user's private resource exists; emit a safe security audit event. |
| INV-02 Publishability | Publication transition requires successful media, moderation and rights gates for the specified territory and effective time. | Reject transition; retain the draft and actionable failed-gate reason. |
| INV-03 Rights coverage | Every payable usage resolves to an approved rights snapshot covering recording, territory and period; approved splits satisfy the configured completeness rule. | Exclude from payable calculation and create a rights exception/hold; never assign an implicit 100% share. |
| INV-04 Playback grant | Grant is short-lived, scoped to account/session, recording and rendition; API does not expose storage credentials. | Deny or expire access; media remains private at origin. |
| INV-05 Evidence idempotency | A stable event key and session/grant binding prevent duplicate or cross-session evidence from increasing qualified usage. | Return the prior result for a duplicate key or reject conflicting reuse; emit a counter/exception. |
| INV-06 Policy reproducibility | Qualification and royalty runs reference immutable policy versions and frozen input snapshots. | Refuse finalization if a referenced policy/input is missing or changed. |
| INV-07 Pool conservation | For every finalized pool and currency, allocations plus explicitly classified residual/holdback equal the distributable amount under the approved rounding policy. | Fail validation; no statements or journals are posted. |
| INV-08 Ledger integrity | Posted debits equal credits per currency; posted lines cannot be updated/deleted; every reversal references the original. | Database/service rejects the write and pages finance engineering if a posting invariant is violated. |
| INV-09 Provider idempotency | Each external operation and webhook has a persisted idempotency/inbox record and provider reference. | Duplicate delivery is a no-op; ambiguous timeout is reconciled before retry. |
| INV-10 Inventory safety | Reservation decrements available inventory atomically; expiry, cancellation and payment transitions release/consume it once. | Reject excess quantity; transaction rollback preserves non-negative inventory. |
| INV-11 Audit completeness | Sensitive actions record actor/service identity, action, resource, time, reason, correlation ID and outcome in protected append-only audit storage. | High-risk action fails closed if required audit persistence is unavailable. |
| INV-12 Recovery evidence | Financial and catalogue recovery can be demonstrated from protected backups and recorded recovery procedures. | Production launch is blocked until restore exercise meets approved RPO/RTO and integrity checks. |

### 21.3 Operational ownership and decision rights

Assign named people and deputies in the production readiness record. The roles below are accountable functions, not placeholder approval by an unspecified engineering team.

| Capability / control | Accountable owner | Responsible operator | Required consultation | Operational boundary |
|---|---|---|---|---|
| Product scope, listener behavior and chart policy | Product owner | Product manager / discovery owner | Artist representatives, engineering, support | Owns user-visible policy and published methodology; cannot approve its own financial controls. |
| Catalogue rights, takedown and dispute | Rights/compliance owner | Rights reviewer / content operations | Legal counsel, artist support, catalogue engineering | Can hold/release content under documented evidence and appeal workflow; cannot edit ledger entries. |
| Stream integrity and qualification | Trust/fraud owner | Integrity analyst / backend on-call | Finance, product, privacy, security | Owns review queue, policy-version rollout and appeals; cannot change finalized statements directly. |
| Revenue close, royalty calculation and ledger | Finance controller | Finance operations plus finance-engineering operator | Product, rights, legal, security | Approves source reconciliation and period close; calculation author and payout approver must be separated for configured high-risk actions. |
| Payout provider operations | Finance controller | Authorized payout operator | Provider support, legal/compliance, security | Verifies beneficiaries, handles unknown outcomes and reconciles provider settlement before closure. |
| Identity, authorization and security incident | Security owner | Security/on-call engineer | Identity owner, privacy/legal, operations | Can revoke sessions/credentials and isolate affected systems; access changes are audited. |
| Service availability, backup and restore | Engineering service owner | Platform/SRE on-call | Security, finance for financial systems, product | Owns SLOs, alert response, deployment rollback and restore tests; publishes incident review actions. |
| Ticket inventory and event-day operations | Events business owner | Event operations lead | Finance, payment provider, venue, support | Owns sale windows, inventory, check-in fallback and refunds under approved funds-flow policy. |
| Privacy, retention and vendor review | Privacy/legal owner | Data steward / service owner | Security, product, vendors | Approves purpose, retention, access and deletion; verifies processor/data-flow register. |

**Separation of duties:** the same individual may hold multiple roles in a small team only where approved compensating controls exist. For royalty finalization and high-risk payouts, require at least two distinct authenticated approvers, immutable audit and a reconciliation report. Record exceptions, duration and review date; never use shared accounts.

**On-call readiness:** every production service and critical business workflow has a primary and backup owner, escalation contact, supported hours, runbook, dependency map and authority to pause the affected workflow. If no staffed response exists for a capability, keep that capability disabled rather than implying 24/7 operations.

### 21.4 Evidence and release acceptance matrix

Evidence must be reproducible and tied to a source revision, build artifact, environment, test data/policy version, run timestamp and reviewer. Store links in the release record; redact credentials and personal information. A screenshot or verbal demo alone is not sufficient for financial, authorization or recovery controls.

| Evidence ID | Scenario and expected result | Minimum retained evidence | Release gate |
|---|---|---|---|
| EV-01 | Artist A attempts to edit, review or publish Artist B's release without an active grant. Every request is denied; no state changes occur; an audit/security event is recorded. | Automated negative authorization test report and audit assertion. | Required before artist portal launch. |
| EV-02 | Release lacks approved rights, has a conflicting split, is out of territory or outside its license window. It cannot be published or played in that scope. | Rights-policy test fixtures, state-transition test report and reviewer workflow evidence. | Required before public catalogue launch. |
| EV-03 | Unscanned, malformed, oversized or failed-transcode media is submitted. Asset remains quarantined; no playback grant can be issued. | Upload/worker integration test report, quarantine record and resource-limit configuration review. | Required before accepting artist uploads. |
| EV-04 | Playback is requested for expired entitlement, unavailable territory, suspended release or expired grant. Access is denied and no qualified stream is recorded. | API integration test report plus CDN/origin access-control check. | Required before streaming launch. |
| EV-05 | A valid evidence event is replayed with the same idempotency key, then conflicting content is sent with that key. First is applied once; duplicate has no second effect; conflict is rejected and observable. | Consumer integration test, event-store uniqueness assertion and duplicate/conflict metrics. | Required before stream counts feed charts or earnings. |
| EV-06 | Synthetic royalty period is calculated twice from the same frozen inputs and policy. Outputs match byte-for-byte or by documented canonical checksum; total allocation conserves the approved pool. | Fixture, policy version, input manifest/checksums, run output and independent finance review. | Required before statements are shown as payable. |
| EV-07 | An unresolved rights claim or open fraud review affects a calculation. The affected amount is held/excluded under approved policy and is not silently assigned to another party. | Test report, exception/hold report and rights/finance sign-off. | Required before royalty finalization. |
| EV-08 | Attempts to post an unbalanced journal, edit a posted line or reverse without a reference. All are rejected; a valid compensating reversal remains balanced and linked. | Database constraint/service tests and immutable journal audit sample. | Required before any production financial posting. |
| EV-09 | Provider sends duplicate webhook; payout request times out after provider acceptance. Duplicate has no extra effect; timeout is reconciled by querying provider before any retry. | Signed webhook fixtures, adapter test report, reconciliation case and operator runbook exercise. | Required before live payment/payout integration. |
| EV-10 | Concurrent buyers reserve more tickets than available; callback arrives late or twice; ticket is checked in twice. Inventory never goes negative/oversells, payment is handled by approved late-payment policy, and second check-in is rejected. | Concurrent load test, provider simulation report, database invariant checks and event-day procedure. | Required before ticket sales. |
| EV-11 | Restore a production-like backup into an isolated environment. Recovered catalogue and ledger samples reconcile; measured recovery meets approved RPO/RTO. | Dated restore report, checksums/reconciliation, timing and action items. | Required before production launch and at the approved recurring cadence. |
| EV-12 | Queue, identity provider, storage/CDN or payment provider degrades. User impact is bounded, no financial state is fabricated, alerts route to the owner and recovery follows runbook. | Failure-injection report, alert delivery evidence and incident exercise review. | Required before relying on the dependency in production. |
| EV-13 | Sensitive admin, finance and rights actions are attempted with missing MFA, insufficient role, stale grant or missing reason/approval. Request is denied and no partial side effect occurs. | Authorization/security test report and audit review sample. | Required before operations console launch. |
| EV-14 | Personal-data access, export, retention expiry and deletion workflow is exercised against approved policy. | Data inventory, test record, deletion/retention evidence and privacy owner sign-off. | Required before loading production personal data. |

### 21.5 Release record and go/no-go checklist

For each release, complete and retain:

```text
Release:
Source revision and artifact digest:
Environment and deployment window:
Applicable policy IDs and versions:
Applicable invariant IDs:
Evidence IDs and report links:
Known exceptions (risk, compensating control, approver, expiry):
Service owner and backup:
Rollback / pause procedure:
RPO and RTO evidence (where applicable):
Product approval:
Rights/legal approval (where applicable):
Finance approval (where applicable):
Security/privacy approval (where applicable):
Go/no-go decision, approver and timestamp:
```

**No-go conditions:** an unapproved business policy is being implemented as if final; a critical invariant has no enforcement or test; an evidence row for the launch scope is missing or failing; no accountable owner or escalation path exists; a financial or rights exception is silently ignored; or rollback/recovery cannot be demonstrated.

### 21.6 Closure rule

An item is closed only when its policy owner has approved the versioned rule, engineering can point to the enforcing boundary, an operational owner accepts the runbook and escalation duty, and the evidence matrix contains passing, reviewable proof. Open policy decisions remain explicit blockers for their dependent capabilities; they are not waived by architecture approval.
