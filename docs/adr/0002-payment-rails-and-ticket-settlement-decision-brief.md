# ADR 0002 — Payment rails, ticket settlement and refunds: decision brief

- **Status:** Proposed (needs decisions from finance, legal and product; engineering does not decide these)
- **Date:** 2026-12-14
- **Decides:** D-05 (payment rails), D-09 (ticket settlement), BP-10 (ticket refunds/seller of record), BP-08 inputs (payout minimums, fees)
- **Why now:** every money path (subscriptions, ticket orders, payouts) is built and tested against the sandbox
  provider only. Nothing further on those paths can ship until these are decided; more engineering does not reduce
  that risk.

## What engineering has already made true (no decision needed)

- Provider-neutral port `PaymentProvider` (collect, collection status, payout, payout status, verify webhook).
  A real adapter is one class plus config; the saga, idempotency, reconciliation, ledger and webhook inbox do not change.
- Unknown outcomes are never retried blindly (BP-08); the reconciler queries status.
- Ticket money is recorded but **not** booked as revenue until D-09 is decided.
- Paid-after-expiry and amount-mismatch ticket orders go to a review state; **nothing is refunded automatically**.
- Payer and destination identifiers are stored encrypted or as keyed fingerprints.

## Decision 1 — D-05: which provider(s) for Zambia

Requirement from the code: ZMW collections and payouts across MTN, Airtel and Zamtel; signed webhooks; a status query
endpoint; idempotent request references; a sandbox.

| Option | What public material says (unverified; must be confirmed in due diligence) | Engineering fit |
|---|---|---|
| Aggregator: pawaPay | Official docs list `MTN_MOMO_ZMB`, `AIRTEL_OAPI_ZMB`, `ZAMTEL_ZMB`; deposits, payouts and refunds; callbacks plus status polling; RFC 9421 request signing; separate sandbox | Good: one adapter covers all three networks, and refunds exist if BP-10 wants them |
| Aggregator: other (e.g. Flutterwave, which reports a Bank of Zambia payment-system licence; others advertise Zambia coverage) | Mostly vendor marketing; Zamtel coverage and payouts vary by vendor | Unknown until docs are reviewed |
| Direct MNO APIs (MTN MoMo, Airtel Money) | Two or three separate integrations, contracts and go-live reviews; MTN callbacks may repeat and should be confirmed by status query | Works with the port, but 2–3× the integration and reconciliation load |

**Recommendation (engineering view only):** shortlist one aggregator with all three networks plus a fallback, and run
due diligence on: Bank of Zambia licence status (BoZ Circular 16/2022 requires partner licence verification; check
whether the newer payment systems Act changes the regime), fees, settlement timing and currency, KYC duties for
payouts, chargeback/refund mechanics, limits (pawaPay's example shows per-transaction limits for MTN Zambia), and SLAs.

**Owners:** finance + legal. **Engineering effort after the decision:** one adapter, its contract tests against the
provider sandbox, and webhook-signature verification — roughly one to two weeks.

## Decision 2 — D-09: who holds ticket money

| Option | Consequence in the system |
|---|---|
| A. Lisha Dunka is seller of record and holds funds | Ticket income goes to a liability account owed to the organiser; settlement to organisers uses the existing payout workflow. Highest regulatory/custody exposure (may itself be a payment-system business; legal must confirm). |
| B. Organiser is seller of record; Lisha Dunka is an agent taking a fee | Only the fee is revenue; the rest is a payable to the organiser. Needs organiser contracts and KYC. |
| C. Provider/marketplace split settlement | The provider pays the organiser directly; Lisha Dunka books only its fee. Least custody; depends on D-05 provider supporting splits. |

**Engineering note:** all three fit the ledger. The current code books nothing, which is the safe default.

## Decision 3 — BP-10: refunds and the review queue

Needed answers: refund policy for cancelled events and for buyers; what happens to paid-after-expiry and amount-mismatch
orders (refund, or honour if seats remain); who approves a refund (dual control?); whether refunds go back through the
provider (needs provider support) or manually.

Until decided, the review queue is worked manually in the database by finance.

## Decision 4 — BP-08 inputs

Payout minimum per currency (`lisha.payments.payout-minimums`; payouts are impossible until set), who bears provider
fees, withholding-tax treatment for artist payouts, and dual-control thresholds.

## Not legal advice

The regulatory points above come from public sources and vendor documentation, not from counsel. They are questions
for legal review, not conclusions.

## Sources consulted

- pawaPay provider list: https://docs.pawapay.io/v2/docs/providers
- pawaPay API usage and signing: https://docs.pawapay.io/using_the_api
- pawaPay deposits: https://docs.pawapay.io/v2/docs/deposits.md
- Flutterwave BoZ licence report: https://thepaypers.com/payments/news/flutterwave-gains-payment-system-licence-from-the-bank-of-zambia
- Zambian payment systems legislation (2026 listing): https://zambialii.org/akn/zm/act/2026/5
