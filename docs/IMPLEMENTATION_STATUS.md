# Implementation status and evidence traceability

Maps the TDS invariants (§21.2) and evidence matrix (§21.4) to enforcing code and automated tests.
"Automated" means a test in `backend/src/test` that runs in CI against real PostgreSQL. Evidence for
release gates still needs a reviewer, a policy version and a retained report (TDS §21.4); a passing
test is necessary, not sufficient.

Last updated: 2026-12-12 — milestone M0/M1/M2 core slice, plus ledger, royalty engine and ticket inventory.

## Invariants

| ID | Enforced in | Automated proof | Status |
|---|---|---|---|
| INV-01 Resource authorization | `identity/AuthorizationService`, every use case in `catalogue`, `ticketing`, `streamintegrity` | `CatalogueAuthorizationTest`, `TicketInventoryTest`, `PlaybackAndEvidenceTest` | Enforced |
| INV-02 Publishability | `catalogue/CatalogueModel.publicationGateFailures`, `CatalogueService.publish` | `CatalogueAuthorizationTest` (EV-02 cases) | Enforced (rights gate is a release-level decision until the Rights module exists) |
| INV-03 Rights coverage | `royalty/RightsResolver` | `StreamshareCalculatorTest` | Enforced in the calculator; rights persistence not built |
| INV-04 Playback grant | `playback/PlaybackGrantSigner`, `PlaybackService` | `PlaybackAndEvidenceTest` | Enforced in API; **CDN edge verifier not built** |
| INV-05 Evidence idempotency | `stream_integrity.evidence` unique key + `StreamIntegrityService.ingest` | `PlaybackAndEvidenceTest` | Enforced |
| INV-06 Policy reproducibility | Append-only `qualification_policies`; decision unique per (session, policy) | `PlaybackAndEvidenceTest`, `QualificationEvaluatorTest` | Partial — royalty run snapshots not persisted yet |
| INV-07 Pool conservation | `StreamshareCalculator` (exact integer apportionment + runtime check) | `StreamshareCalculatorTest` (300 randomized pools) | Enforced |
| INV-08 Ledger integrity | `V2__finance_ledger.sql` triggers/constraints + `LedgerService` | `LedgerIntegrityTest` | Enforced at DB level |
| INV-09 Provider idempotency | — | — | **Not built** (no payment adapters yet) |
| INV-10 Inventory safety | Conditional UPDATE + `ck_inventory_bounds` + exactly-once expiry | `TicketInventoryTest` (60 concurrent buyers / 10 seats) | Enforced |
| INV-11 Audit completeness | `identity/AuditLog` (same-tx success, independent-tx denial), append-only table | `CatalogueAuthorizationTest` | Enforced for implemented actions |
| INV-12 Recovery evidence | — | — | **Not built** (operational) |

## Evidence matrix

| ID | Automated coverage | Gaps before the gate can close |
|---|---|---|
| EV-01 | `CatalogueAuthorizationTest` | Reviewer sign-off |
| EV-02 | `CatalogueAuthorizationTest` | Territory/window rights at recording level; Rights module |
| EV-03 | — | Upload pipeline, scanning, FFmpeg worker not built |
| EV-04 | `PlaybackAndEvidenceTest` | CDN/origin access-control check |
| EV-05 | `PlaybackAndEvidenceTest` | Duplicate/conflict metrics |
| EV-06 | `StreamshareCalculatorTest` | Persisted run artifact + independent finance review |
| EV-07 | `StreamshareCalculatorTest` | Fraud-review holds; persisted exception report |
| EV-08 | `LedgerIntegrityTest` | Chart of accounts approval |
| EV-09 | — | Payment adapters not built |
| EV-10 | `TicketInventoryTest` | Payment provider simulation; event-day procedure |
| EV-11, EV-12, EV-14 | — | Operational exercises |
| EV-13 | `CatalogueAuthorizationTest` (MFA required for platform roles) | Dual control for payouts/royalty finalization |

## Deliberately not built yet (next increments, in dependency order)

1. **Royalty run persistence and finalization** — persist frozen inputs + `CalculationResult`, two-person approval, then post accrual journals via `LedgerService`.
2. **Media pipeline (M1)** — presigned MinIO uploads, quarantine, malware scan, isolated FFmpeg worker, renditions, CDN token verification at the edge.
3. **Rights module** — rights claims/splits per recording, territory/time windows, disputes; feeds `RightsSnapshot`.
4. **Transactional outbox** — Spring Modulith event publication registry (JDBC) for `ReleasePublished`, etc.
5. **Payment adapters (INV-09)** — provider-neutral port; Zambia rails chosen per D-05.
6. **Listener library, search, charts, awards (M4)**.
7. **Clients** — Next.js web/artist portal and Flutter app, generated from the OpenAPI contract.

## Open policy decisions this code intentionally does not choose

Royalty allocation rate, stream qualification threshold, free-tier quality, payment providers, hosting region,
reservation TTL, and MFA provider configuration are all external configuration or approved policy rows
(TDS §21.1). With no approved qualification policy, nothing qualifies; with no free-tier setting, streaming
requires an entitlement.
