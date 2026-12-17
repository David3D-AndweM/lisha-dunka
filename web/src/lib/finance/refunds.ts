import { z } from "zod";
import type { components } from "@/lib/api/schema";
import { formatMoney } from "@/lib/format";

export type Refund = components["schemas"]["RefundView"];
export type RefundStatus = Refund["status"];

export const REFUND_STATUSES = ["PROPOSED", "SUBMITTING", "SUBMITTED", "UNKNOWN", "SUCCEEDED", "FAILED", "REJECTED"] as const satisfies readonly RefundStatus[];

/** A status from the URL, or null. Anything unrecognised is dropped rather than sent to the API. */
export function refundStatusOf(value: unknown): RefundStatus | null {
  if (typeof value !== "string") return null;
  const upper = value.toUpperCase() as RefundStatus;
  return REFUND_STATUSES.includes(upper) ? upper : null;
}

const MAX_NOTE = 500;

const refundId = z.preprocess(
  (v) => (typeof v === "string" ? v.trim().toLowerCase() : ""),
  z.uuid({ error: "That is not a refund we can act on." }),
);

/** Every decision is recorded against the person who made it, so a reason is required, not optional. */
const decisionNote = z.preprocess(
  (v) => (typeof v === "string" ? v.trim() : ""),
  z.string().min(1, { error: "Say why you are making this decision." }).max(MAX_NOTE, { error: `Keep the reason under ${MAX_NOTE} characters.` }),
);

/**
 * Approving moves real money, so only the exact string "true" approves: a missing or malformed checkbox value can
 * never be read as consent.
 */
export const refundDecisionInput = z.object({
  refundId,
  approve: z.preprocess((v) => v === "true", z.boolean()),
  note: decisionNote,
});

export const refundReproposeInput = z.object({ refundId, note: decisionNote });

export type RefundDecisionInput = z.output<typeof refundDecisionInput>;

interface DescribedRefund {
  /** What happened, in the reviewer's words. */
  readonly headline: string;
  /** What approving this refund will do to the buyer's order. */
  readonly outcome: string;
  /** Exactly what the payer will see from the provider; never paraphrased here. */
  readonly payerNote: string;
  readonly amount: string;
  readonly awaitingDecision: boolean;
  readonly canRepropose: boolean;
  /** A state no one is working on: it needs a person, not a wait. */
  readonly needsAttention: boolean;
  readonly attemptLabel: string | null;
  readonly statusLabel: string;
}

const REASONS: Readonly<Record<Refund["reason"], { headline: string; outcome: string }>> = {
  UNDERPAYMENT: {
    headline: "Paid less than the order came to",
    outcome: "No tickets were issued and the seats went back on sale. Approving returns everything they paid.",
  },
  OVERPAYMENT_EXCESS: {
    headline: "Paid more than the order came to",
    outcome: "The buyer keeps their tickets. Approving returns only the extra amount.",
  },
  LATE_NO_STOCK: {
    headline: "Paid after the tickets had sold out",
    outcome: "No tickets were issued. Approving returns everything they paid.",
  },
};

const STATUS_LABELS: Readonly<Record<RefundStatus, string>> = {
  PROPOSED: "Waiting for a decision",
  SUBMITTING: "Being sent",
  SUBMITTED: "Sent, waiting for the provider",
  UNKNOWN: "Provider did not confirm",
  SUCCEEDED: "Paid back",
  FAILED: "Could not be paid",
  REJECTED: "Declined",
};

/** Needs a person: either nobody has decided, or the money is stuck between us and the provider. */
const ATTENTION: readonly RefundStatus[] = ["PROPOSED", "UNKNOWN", "FAILED"];

export function describeRefund(refund: Refund): DescribedRefund {
  const reason = REASONS[refund.reason];
  return {
    headline: reason.headline,
    outcome: reason.outcome,
    payerNote: refund.note,
    amount: formatMoney(refund.amountMinor, refund.currency),
    awaitingDecision: refund.status === "PROPOSED",
    canRepropose: refund.status === "FAILED",
    needsAttention: ATTENTION.includes(refund.status),
    attemptLabel: refund.attempt > 1 ? `Attempt ${refund.attempt}` : null,
    statusLabel: STATUS_LABELS[refund.status],
  };
}
