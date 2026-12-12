# Implementation status and evidence traceability

Maps the TDS invariants (§21.2) and evidence matrix (§21.4) to enforcing code and automated tests.
"Automated" means a test in `backend/src/test` that runs in CI against real PostgreSQL. Evidence for
release gates still needs a reviewer, a policy version and a retained report (TDS §21.4); a passing
test is necessary, not sufficient.

Last updated: 2026-12-12 — M0/M1/M2 core slice, ledger, ticket inventory, Rights module, royalty runs and the media pipeline, artwork, worker isolation, revenue reconciliation and provider-neutral payments.

## Invariants

| ID | Enforced in | Automated proof | Status |
|---|---|---|---|
| INV-01 Resource authorization | `identity/AuthorizationService`, every use case in `catalogue`, `ticketing`, `streamintegrity` | `CatalogueAuthorizationTest`, `TicketInventoryTest`, `PlaybackAndEvidenceTest` | Enforced |
| INV-02 Publishability | `catalogue/CatalogueModel.publicationGateFailures`, `CatalogueService.publish` | `CatalogueAuthorizationTest` (EV-02 cases) | Enforced (rights gate is a release-level decision until the Rights module exists) |
| INV-03 Rights coverage | `rights/RightsService` (versioned, reviewed splits totalling 10,000 bps) + `royalty/RightsResolver` | `StreamshareCalculatorTest`, `RoyaltyRunWorkflowTest` | Enforced |
| INV-04 Playback grant | `playback/PlaybackGrantSigner` (grant as path prefix), `infra/edge/verify-grant.mjs` | `PlaybackAndEvidenceTest`, `GrantContractTest` + `verify-grant.test.mjs` (shared vectors) | Enforced; edge reference implementation must be deployed on the chosen CDN |
| INV-05 Evidence idempotency | `stream_integrity.evidence` unique key + `StreamIntegrityService.ingest` | `PlaybackAndEvidenceTest` | Enforced |
| INV-06 Policy reproducibility | Append-only stream and royalty policies; frozen run inputs/outputs; checksum re-verified before finalization | `RoyaltyRunWorkflowTest`, `PlaybackAndEvidenceTest` | Enforced |
| INV-07 Pool conservation | `StreamshareCalculator` (exact integer apportionment + runtime check) | `StreamshareCalculatorTest` (300 randomized pools) | Enforced |
| INV-08 Ledger integrity | `V2__finance_ledger.sql` triggers/constraints + `LedgerService` | `LedgerIntegrityTest` | Enforced at DB level |
| INV-09 Provider idempotency | Our id is the provider reference; webhook inbox de-duplicates by event id; signature + timestamp window; timeouts become UNKNOWN and are resolved by status query, never resubmitted (`payments/*`) | `CheckoutAndWebhookTest`, `PayoutTest`, `RevenueReconciliationTest` | Enforced against the sandbox; each real adapter must pass the same suite |
| INV-10 Inventory safety | Conditional UPDATE + `ck_inventory_bounds` + exactly-once expiry | `TicketInventoryTest` (60 concurrent buyers / 10 seats) | Enforced |
| INV-11 Audit completeness | `identity/AuditLog` (same-tx success, independent-tx denial), append-only table | `CatalogueAuthorizationTest` | Enforced for implemented actions |
| INV-12 Recovery evidence | — | — | **Not built** (operational) |

## Evidence matrix

| ID | Automated coverage | Gaps before the gate can close |
|---|---|---|
| EV-01 | `CatalogueAuthorizationTest` | Reviewer sign-off |
| EV-02 | `CatalogueAuthorizationTest` | Territory/window rights at recording level; Rights module |
| EV-03 | `MediaPipelineTest`, `ArtworkPipelineTest`, `ScannerAndToolsTest`, `WorkerModeSecurityTest` (checksum, non-audio, EICAR, video, too-short, non-square/small artwork, EXIF stripping, scanner outage, stale-upload race, abandoned-upload expiry; real FFmpeg) | Image build and the hardened worker deployment exercised in staging (`infra/deploy/compose.production-example.yml`); real clamd |
| EV-04 | `PlaybackAndEvidenceTest` | CDN/origin access-control check |
| EV-05 | `PlaybackAndEvidenceTest` | Duplicate/conflict metrics |
| EV-06 | `StreamshareCalculatorTest`, `RoyaltyRunWorkflowTest` (tampered inputs block finalization) | Independent finance review of a synthetic period |
| EV-07 | `StreamshareCalculatorTest`, `RoyaltyRunWorkflowTest` (disputed rights held, posted to ROYALTY_HELD) | Fraud-review holds; hold release workflow |
| EV-08 | `LedgerIntegrityTest` | Chart of accounts approval |
| EV-09 | `CheckoutAndWebhookTest`, `PayoutTest` (duplicate/forged/stale webhooks, timeout-after-accept, timeout-before-arrival, amount mismatch, provider rejection with ledger reversal) | Same scenarios against each real provider's sandbox once D-05 selects them |
| EV-10 | `TicketInventoryTest` | Payment provider simulation; event-day procedure |
| EV-11, EV-12, EV-14 | — | Operational exercises |
| EV-13 | `CatalogueAuthorizationTest` (MFA), `RoyaltyRunWorkflowTest` (calculator ≠ approver), `PayoutTest` (payee ≠ reviewer ≠ approver, also DB constraints) | Reviewer sign-off |

## Deliberately not built yet (next increments, in dependency order)

1. **Real payment adapters (D-05)**: one adapter per selected provider implementing `PaymentProvider`, each passing the checkout/payout scenario suite against the provider's own sandbox; adapter HTTP timeouts must stay below `lisha.payments.recheck-after`.
2. **Hold release workflow**: when a dispute resolves, move ROYALTY_HELD to payees through a reviewed journal.
3. **Transactional outbox**: Spring Modulith event publication registry for `ReleasePublished`, `RoyaltyRunFinalized`, and similar events.
4. **Listener library, search, charts, awards (M4)**.
5. **Clients**: Next.js web/artist portal and Flutter app, generated from the OpenAPI contract.

## Open policy decisions this code intentionally does not choose

- **Tax on subscriptions:** checkout records captures with zero tax because the tax treatment of plan prices (e.g. VAT-inclusive pricing) is not yet decided. Finance must decide before live sales; the revenue model already carries tax.
- **Payout minimums:** `lisha.payments.payout-minimums` is empty by default, so payouts are disabled until finance approves per-currency values.


Royalty allocation rate, stream qualification threshold, free-tier quality, payment providers, hosting region,
reservation TTL, and MFA provider configuration are all external configuration or approved policy rows
(TDS §21.1). With no approved qualification policy, nothing qualifies; with no free-tier setting, streaming
requires an entitlement.
