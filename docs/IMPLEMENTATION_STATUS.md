# Implementation status and evidence traceability

Maps the TDS invariants (§21.2) and evidence matrix (§21.4) to enforcing code and automated tests.
"Automated" means a test in `backend/src/test` that runs in CI against real PostgreSQL. Evidence for
release gates still needs a reviewer, a policy version and a retained report (TDS §21.4); a passing
test is necessary, not sufficient.

Last updated: 2026-12-14 — ticket orders (payment-confirmed issuance); earlier: M0/M1/M2 core slice, ledger, ticket inventory, Rights module, royalty runs and the media pipeline, artwork, worker isolation, revenue reconciliation, provider-neutral payments, held-royalty release, listener web client, the artist studio (web), and a review-hardening pass (security, data integrity, rate limiting, cross-browser, visual and performance checks).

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
| Projection rebuildability (§6.4 inv. 8) | Search is an outbox-fed projection with `SearchProjector.rebuild()` | `DiscoveryTest` | Enforced |
| INV-11 Audit completeness | `identity/AuditLog` (same-tx success, independent-tx denial), append-only table | `CatalogueAuthorizationTest` | Enforced for implemented actions |
| INV-12 Recovery evidence | — | — | **Not built** (operational) |

## Evidence matrix

| ID | Automated coverage | Gaps before the gate can close |
|---|---|---|
| EV-01 | `CatalogueAuthorizationTest`, `ArtistStudioTest` (portal reads: catalogue, drafts, rights, media status; revoked grants; every denial audited; mutation-tested), `MediaStatusViewTest`; e2e `studio.spec.ts` (another artist's release and catalogue are not found) | Reviewer sign-off (required before artist portal launch) |
| EV-02 | `CatalogueAuthorizationTest` | Territory/window rights at recording level; Rights module |
| EV-03 | `MediaPipelineTest`, `ArtworkPipelineTest`, `ScannerAndToolsTest`, `WorkerModeSecurityTest` (checksum, non-audio, EICAR, video, too-short, non-square/small artwork, EXIF stripping, scanner outage, stale-upload race, abandoned-upload expiry; real FFmpeg) | Image build and the hardened worker deployment exercised in staging (`infra/deploy/compose.production-example.yml`); real clamd |
| EV-04 | `PlaybackAndEvidenceTest` | CDN/origin access-control check |
| EV-05 | `PlaybackAndEvidenceTest` | Duplicate/conflict metrics |
| EV-06 | `StreamshareCalculatorTest`, `RoyaltyRunWorkflowTest` (tampered inputs block finalization) | Independent finance review of a synthetic period |
| EV-07 | `StreamshareCalculatorTest`, `RoyaltyRunWorkflowTest` (disputed rights held; released after resolution with dual control; releases reversed when the run is corrected; mutation-tested) | Fraud-review holds; policy for holds never resolved (unclaimed royalties) |
| EV-08 | `LedgerIntegrityTest` | Chart of accounts approval |
| EV-09 | `CheckoutAndWebhookTest`, `PayoutTest` (duplicate/forged/stale webhooks, timeout-after-accept, timeout-before-arrival, amount mismatch, provider rejection with ledger reversal) | Same scenarios against each real provider's sandbox once D-05 selects them |
| EV-10 | `TicketInventoryTest`, `TicketOrderTest` (tickets only after confirmed payment; duplicate callbacks; refused, failed and never-received payments return stock exactly once; late and mismatched payments go to review; hold kept for the payment window; listener failure rolls back and the webhook asks for a retry; a failing item does not stall the reconciler; concurrent idempotent retries; mutation-tested) | Each real provider's sandbox (D-05); event-day procedure; load test of a popular sale; refund execution and ledger entries for ticket money (D-09) |
| EV-11, EV-12, EV-14 | — | Operational exercises |
| BP-11 Charts | Versioned, product-owner-approved methodology; qualified listener-days only; immutable snapshots with input checksum | `DiscoveryTest` | Enforced |
| EV-13 | `CatalogueAuthorizationTest` (MFA), `RoyaltyRunWorkflowTest` (calculator ≠ approver), `PayoutTest` (payee ≠ reviewer ≠ approver, also DB constraints) | Reviewer sign-off |

## Artist studio (web, 2026-12-13)

`/studio` in `web/`: artist profiles, a paged catalogue, a release workbench (readiness checklist computed by the
domain, cover artwork, tracks, audio uploads, rights splits, payees, submit for review, reopen after rejection) and
royalty statements. Backend additions: `GET /me/artists`, `GET /artists/{id}/releases` (keyset paged),
`GET /releases/{id}/draft` now returns open gates and the reviewer's note, `POST /releases/{id}/reopen`,
`GET /recordings/{id}/rights`, `GET /rights-parties`, `GET /releases/{id}/media-status` (scanner signatures hidden);
V15 indexes. Uploads go browser → presigned URL on the quarantine bucket (never through the web or API servers),
hashed with a streaming SHA-256 so 500 MB masters need constant memory; the web server refuses upload URLs outside
`LISHA_UPLOAD_ORIGIN`. `ApiContractTest` now also compares schemas, not only operations.

## Ticket orders (2026-12-14)

`POST /api/v1/orders` turns the caller's held reservation into an order and a payment collection in one transaction
(amount from the reservation, never the client); the provider is called after commit. When the collection reaches a
final state, `CheckoutService` publishes `CollectionSettled` inside that transaction and `OrderService` reacts there:
paid in time → tickets issued; payment refused, failed or never received → stock returned at once; paid after the hold
lapsed, or after a failure → `LATE_PAYMENT_REVIEW`, no tickets; different amount → `AMOUNT_REVIEW`. If ticketing
cannot apply the outcome, the payment state and webhook inbox row roll back and the webhook answers 503 so the
provider retries; the reconciler handles each item on its own, so one such order cannot stall the rest. Placing an order keeps the hold for `lisha.ticketing.payment-window` (15 min). Free reservations
are confirmed without a payment. `GET /api/v1/orders/{id}` shows ticket codes to the buyer only, with
`Cache-Control: no-store`. V17/V18. Independent database, security and Kotlin reviews; every HIGH/MEDIUM fixed test-first.

Known limits:
- **Ticket money is not in the ledger.** Who holds it and how organizers are settled is decision D-09; until then
  ticket collections are recorded in `payments.collections` only and are not booked as platform revenue.
- **Orders in review need people.** Nothing refunds automatically (BP-10 refund policy is undecided); finance works
  from `ticketing.orders` where status is `LATE_PAYMENT_REVIEW` or `AMOUNT_REVIEW` (indexed). No console yet.
- Payer and payout-destination fingerprints are keyed HMACs since V19 (one key per purpose, derived from
  `LISHA_PAYMENTS_DESTINATION_KEY`); earlier unkeyed SHA-256 values were scrubbed, so retrying a pre-upgrade request
  with the same Idempotency-Key gets 409 instead of a replay. Rotating that key has the same one-off effect.
  **Operational:** after V19 runs on a database that held real data, run `VACUUM` on `payments.collections`,
  `payments.beneficiaries` and `ticketing.orders`, and treat older backups and WAL archives as still holding the
  reversible values until they expire.

## Review hardening (2026-12-13)

Three rounds of independent review (security, database, Kotlin, TypeScript); every CRITICAL/HIGH/MEDIUM finding fixed,
each with a test that failed first; key behaviours also checked by deliberately breaking them (the test must fail).
- **TDS §7.1 rate limiting**: Bucket4j in Redis, by network (before token decoding), account, OAuth client and sensitive
  operation; `429` + `Retry-After` (forwarded by the BFF); per-instance in-memory buckets when Redis is down; refunds so
  refused requests do not drain shared buckets. `RateLimitTest`.
- **Edge trust**: territory and client address honoured only with `LISHA_EDGE_SECRET` (API and web origin); the BFF
  forwards both. Zero-downtime rotation via `LISHA_EDGE_SECRET_PREVIOUS` (accepted, never sent; README procedure). Closes "client-reported territory is untrusted". `TrustedEdgeTest`, `security.test.ts`, listener e2e.
- **Data integrity in the schema** (V16): one approved rights statement per recording; hold-release state shape,
  transitions, immutable proposals and write-once decisions. `SchemaGuardsTest`. Rights decisions serialized per
  recording, approval re-checks rights, explicit dispute adjudication; chart generation transactional and serialized;
  deadlock-free lock order for hold-release decisions; search projection serialized.
- **Disclosure**: allow-listed artist-facing rejection reasons; library validation messages never echoed; API docs off
  by default; denials audited against the targeted resource (INV-01).
- **Web**: open-redirect fix, upload cancel race, persistent live regions, liked state everywhere, liked songs and
  playlists paged, bounded and logged batch lookups, outage vs not-found, WCAG 2.5.8 like target, 320 px overflow fix.
- **Checks now in the suite**: Chromium, Firefox and WebKit e2e with axe; visual regression at 320/768/1024/1440 in both
  themes (macOS baselines; Linux baselines pending, see README); Lighthouse budgets (`npm run perf`): all within budget
  (mobile LCP ≈ 0.65 s, TBT ≤ 66 ms, CLS 0; landing JS 143 KB of a 150 KB budget).

Known limits: Firefox axe scans of studio pages run on a fresh load of the same URL (Playwright's Firefox build crashes
when axe runs on a React-updated document; journeys pass without axe; not reproduced in stock Firefox, which is not
installed here). Lab performance only (local mock, no CDN, no images).

## Payment rails and ticket funds (2026-12-15)

Decisions: D-05 direct MNO APIs, D-09 option A ([ADR 0002](adr/0002-payment-rails-and-ticket-settlement-decision-brief.md)).

- **MTN MoMo adapter** (`payments/mtn`): collections (request-to-pay) and payouts (transfer), per-product tokens,
  our id as `X-Reference-Id` (a retry is answered 409 and treated as already accepted), timeouts and 5xx are unknown
  outcomes resolved by status query, callbacks are unsigned so they only prompt a status query. Webhooks accept PUT
  as well as POST. Off unless `LISHA_MTN_ENABLED=true` with complete credentials; startup fails on incomplete config.
- **Verified against an in-process model of the MTN API, not against MTN.** Before real money: run it on MTN's
  sandbox with real sandbox credentials, confirm callback method/body and error codes against MTN's current docs,
  and pass MTN's go-live review. Both adapters pass `PaymentProviderContract`.
- **Ticket funds** are booked as a liability (`TICKET_FUNDS_HELD`) on every receipt, including late and
  different-amount payments; refused payments book nothing.
- Unsigned callbacks (any provider, MTN today) are handled defensively by the core: unknown references are dropped
  before any provider call or write, "no record" is not read as failure while a request is younger than
  `recheck-after`, the inbox key comes from the confirmed state (a forged callback cannot claim a genuine event id),
  and a failed status query answers 503 so the provider retries.
- **MTN certification checklist** (before real money): callback method (PUT vs POST) and body; error codes for
  refusals; whether a request can briefly return 404 on status after a timed-out submit (if longer than
  `recheck-after`, raise it, or an order could fail and then be paid, which lands in LATE_PAYMENT_REVIEW);
  `expires_in` and token reuse; production base URL and target environment for Zambia.
- A provider reporting a different currency than requested is booked in that currency and the order goes to
  AMOUNT_REVIEW; finance must resolve such balances manually.
- Not yet: Airtel Money adapter, Zamtel (no public API found), organiser settlement and platform fee, refunds.

## Refunds, review, tax and payout policy (2026-12-16)

Owner decisions: [ADR 0003](adr/0003-refunds-review-payout-minimum-and-tax.md).

- **Late ticket payments are valid.** A payment confirmed after the hold lapsed (or after a reported failure) issues
  the tickets if the seats can still be had: a hold not yet swept keeps its seats; a released one re-takes them
  through one guarded update, so nothing is oversold. If the seats are gone, the order becomes REFUND_PENDING and a
  full refund is proposed.
- **Amounts that do not match.** Less than due → no tickets, seats returned, everything collected is proposed for
  refund. More than due → tickets issued and the excess proposed for refund, with a note naming the order.
- **A finance user decides every refund** (`MANAGE_REFUNDS`, `GET/POST /api/v1/finance/refunds`). The system only
  proposes: amount, reason and the note the payer will see. Approving pays it back through the provider that took the
  payment; a failed refund is reversed in the ledger and can be proposed again. Refunds of one payment can never add
  up to more than was collected.
- **The payer's number is now kept encrypted** (`payments.collections.payer_ciphertext`, the same cipher as payout
  destinations) solely so a refund can be paid back to it. Payments taken before V21 have none; those refunds must be
  paid manually (the API says so rather than guessing).
- **VAT (16%, prices VAT-inclusive)** is recorded on subscription captures and, on a completed ticket sale, moved
  from `TICKET_FUNDS_HELD` to `TAX_PAYABLE`. An unfulfilled order carries no VAT.
- **Withholding on payouts** (15% resident, 20% non-resident): the whole gross leaves the payee's balance, the tax is
  credited to `WHT_PAYABLE` and only the net is sent. Finance records the payee's tax residency when verifying a
  beneficiary; a beneficiary verified before V22 is withheld at the higher rate until a residency is recorded.
- **Tax rates are scheduled, never edited** (`finance.tax_rates`, append-only, basis points, effective dates,
  `MANAGE_TAX`). Rates cannot be backdated, so past calculations can always be reproduced.
- **Payouts: ZMW only, minimum K50** (`lisha.payments.payout-minimums`).
- **The payment window is 30 minutes** (`lisha.ticketing.payment-window`), so a slow wallet approval normally lands
  while the seats are still held; browsing holds stay at 10 minutes.
- **Rates are from PwC's Zambia summaries, not ZRA.** A tax adviser must confirm them, and whether streaming
  royalties and ticket sales are treated as assumed here, before real money moves.
- **The finance console** (`/finance/refunds`, web) is the screen finance works the queue in: each refund leads with
  the amount, what happened and what approving will do, quotes the note the payer will receive, and requires a
  written reason before any decision. A failed refund can be proposed again from there. Someone without the role is
  told so rather than shown the queue.
- Not yet: organiser settlement
  and the platform fee, the Airtel adapter, Zamtel.

### Accessibility note (2026-12-17)

`--color-danger` and `--color-malachite` had no dark-theme values, so in dark mode the eyebrow ink sat at 2.1:1 and
error text at 2.8:1 — below WCAG AA — on every page that used them. Both now have dark values (6.8:1 and 6.5:1).
The axe scans never caught it: axe reports contrast it cannot resolve as "incomplete", not a violation, and the
suite only failed on violations. `web/e2e/contrast.spec.ts` now measures the painted pixels of the semantic inks
directly, with WCAG's larger-text threshold applied by the element's own size and weight.

## Deliberately not built yet (next increments, in dependency order)

1. **Real payment adapters (D-05)**: one adapter per selected provider implementing `PaymentProvider`, each passing the checkout/payout scenario suite against the provider's own sandbox; adapter HTTP timeouts must stay below `lisha.payments.recheck-after`.
2. **Clients**: Flutter app. Artist studio follow-ups: member management UI (invite a manager), payout requests and
   beneficiary registration, release territory/window editing, a rights-reviewer and content-reviewer console.
3. **Discovery depth**: trending (growth-weighted), genre/emerging-artist surfaces, personalised recommendations, awards voting (TDS §11).
4. **Ticketing after D-09**: ledger entries for ticket money (organizer liability, service fees, settlement), refunds and
   chargebacks, and a finance console for orders in review. Web/app ticket purchase UI.

## Open policy decisions this code intentionally does not choose

The payment, ticket-settlement and refund decisions are laid out with options and consequences in
[ADR 0002](adr/0002-payment-rails-and-ticket-settlement-decision-brief.md) (proposed; needs finance and legal).
A real payment adapter must pass `PaymentProviderContract` (backend tests) against its provider's sandbox before it is
enabled; the sandbox adapter passes it today.

- **Tax on subscriptions:** checkout records captures with zero tax because the tax treatment of plan prices (e.g. VAT-inclusive pricing) is not yet decided. Finance must decide before live sales; the revenue model already carries tax.
- **Ticket settlement (D-09) and refunds (BP-10):** seller of record, who holds ticket money, organizer settlement,
  service fees, and what happens to late or mismatched payments (refund or honour). Decides the ledger entries above.
- **Unclaimed royalties:** holds whose rights are never resolved stay in ROYALTY_HELD indefinitely. How long to hold, and what happens afterwards, is a legal/finance decision (TDS §19 item 3).
- **Payout minimums:** `lisha.payments.payout-minimums` is empty by default, so payouts are disabled until finance approves per-currency values.


Royalty allocation rate, stream qualification threshold, free-tier quality, payment providers, hosting region,
reservation TTL, and MFA provider configuration are all external configuration or approved policy rows
(TDS §21.1). With no approved qualification policy, nothing qualifies; with no free-tier setting, streaming
requires an entitlement.
