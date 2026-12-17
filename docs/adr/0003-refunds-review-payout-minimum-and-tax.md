# ADR 0003 — Refunds and review (BP-10), payout minimum (BP-08) and tax

- **Status:** Accepted by the product owner, 2026-12-15. Tax rates still need confirmation by a tax adviser (see below).
- **Builds on:** [ADR 0002](0002-payment-rails-and-ticket-settlement-decision-brief.md) (D-05 direct MNO APIs, D-09 option A).

## Decisions

| Topic | Decision |
|---|---|
| Late ticket payment (paid after the hold expired, or after a reported failure) | **Valid.** Tickets are issued if seats are still available; if not, the full amount is refunded. |
| Time to pay | The owner asked for "enough time", so the hold is kept **30 minutes** once payment starts (`lisha.ticketing.payment-window`, was 15). Browsing holds stay at 10 minutes; only starting a payment extends them. A refund is a poor substitute for tickets, so the window should be comfortably longer than a slow wallet approval; raise it if real approvals run longer. |
| Underpayment (provider collected less than the order total) | Order is not fulfilled; the **full amount collected is refunded**. |
| Overpayment (collected more than the order total) | **Tickets are issued and the excess is refunded**, with a note naming the order and the reason. |
| Who acts on refunds | A **finance user** reviews and approves every refund in a management screen; the system proposes the refund, amount and note. Every decision is audited. |
| Payout currency and minimum (BP-08) | **ZMW only** at launch; minimum payout **K50** (5 000 ngwee). |
| VAT | **16% on sales**, prices are **VAT-inclusive** (VAT = price × 16/116). Applies to subscriptions and to ticket sales (Lisha Dunka is seller of record under D-09 A). |
| Withholding tax on payouts | Deducted from artist/organiser payouts: **15% resident, 20% non-resident**; treaty reductions handled manually. |
| Tax rates | Stored with effective dates and editable by a finance user; changes are prospective and audited. |

## Consequences in the system

- Refunds are their own record (`payments.refunds`) with a review step, submission through the provider that took
  the payment, unknown-outcome handling and reconciliation, like payouts. Refunds of one payment can never add up to
  more than it collected, including under concurrent proposals.
- A refund the provider reports with a different amount is parked as `UNKNOWN` for finance (the money stays in
  `REFUND_TRANSIT` until a person resolves it), the same way a mismatched collection is.
- To refund, the payer's number must be kept: it is stored encrypted (as payout destinations are), and only for
  this purpose.
- Ticket money: received → `TICKET_FUNDS_HELD:<ccy>`; on ticket issue the VAT share of the order total moves to
  `TAX_PAYABLE:<ccy>`; an approved refund moves out of `TICKET_FUNDS_HELD:<ccy>` into `REFUND_TRANSIT:<provider>:<ccy>`
  and, once the provider confirms it, out of `PAYMENT_CLEARING:<provider>:<ccy>`.
- Payouts: the gross leaves the artist's payable, the withholding is credited to `WHT_PAYABLE:<ccy>` and only the net
  reaches `PAYOUT_CLEARING:<provider>:<ccy>`. A beneficiary's tax residency is recorded when finance verifies it; one
  verified before this change is withheld at the higher rate until a residency is recorded.

## Tax rates: source and caveat

Initial rates come from PwC's Zambia tax summaries (VAT standard rate 16%; withholding on royalties 15% resident,
20% non-resident), not from ZRA directly. PwC also mentions a royalty WHT exemption whose scope is unverified, and a
VAT amendment effective 1 January 2026. A tax adviser must confirm the rates and whether artist streaming royalties
and ticket sales are treated as assumed here before real money moves. The code does not decide tax law.

- https://taxsummaries.pwc.com/zambia/corporate/other-taxes
- https://taxsummaries.pwc.com/Zambia/Corporate/Withholding-taxes
