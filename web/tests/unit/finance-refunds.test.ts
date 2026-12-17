import { describe, expect, it } from "vitest";
import { describeRefund, REFUND_STATUSES, refundDecisionInput, refundReproposeInput, refundStatusOf } from "@/lib/finance/refunds";
import { parseForm } from "@/lib/studio/schemas";

const form = (fields: Record<string, string>): FormData => {
  const data = new FormData();
  for (const [key, value] of Object.entries(fields)) data.append(key, value);
  return data;
};

const REFUND = "44444444-4444-4444-8444-444444444444";

describe("refund decision input", () => {
  it("accepts an approval with a reason", () => {
    const result = parseForm(refundDecisionInput, form({ refundId: REFUND, approve: "true", note: " paid the wrong amount at the wallet " }));
    expect(result).toEqual({ ok: true, data: { refundId: REFUND, approve: true, note: "paid the wrong amount at the wallet" } });
  });

  it("treats anything but true as a rejection, so a missing checkbox never approves a payment", () => {
    for (const approve of ["false", "", "on", "1", "TRUE"]) {
      const result = parseForm(refundDecisionInput, form({ refundId: REFUND, approve, note: "checked with the payer" }));
      expect(result.ok && result.data.approve, `approve=${approve}`).toBe(false);
    }
  });

  it("requires a note, because every decision is recorded against the person who made it", () => {
    const blank = parseForm(refundDecisionInput, form({ refundId: REFUND, approve: "true", note: "   " }));
    expect(blank.ok).toBe(false);
    expect(blank.ok === false && blank.message).toMatch(/why/i);
  });

  it("refuses a note longer than the API accepts, rather than letting the API truncate it", () => {
    const long = parseForm(refundDecisionInput, form({ refundId: REFUND, approve: "false", note: "x".repeat(501) }));
    expect(long.ok).toBe(false);
  });

  it("refuses an identifier that is not a refund id", () => {
    expect(parseForm(refundDecisionInput, form({ refundId: "not-a-uuid", approve: "true", note: "ok" })).ok).toBe(false);
  });

  it("validates a re-proposal the same way", () => {
    expect(parseForm(refundReproposeInput, form({ refundId: REFUND, note: "payer gave a new number by phone" })).ok).toBe(true);
    expect(parseForm(refundReproposeInput, form({ refundId: REFUND, note: "" })).ok).toBe(false);
  });
});

describe("refund status", () => {
  it("only accepts statuses the API documents", () => {
    expect(refundStatusOf("PROPOSED")).toBe("PROPOSED");
    expect(refundStatusOf("proposed")).toBe("PROPOSED");
    expect(refundStatusOf("NOPE")).toBeNull();
    expect(refundStatusOf(undefined)).toBeNull();
    expect(REFUND_STATUSES).toContain("SUCCEEDED");
  });
});

describe("what a reviewer is told", () => {
  const base = {
    id: REFUND,
    collectionId: "55555555-5555-4555-8555-555555555555",
    attempt: 1,
    amountMinor: 50_000,
    currency: "ZMW",
    provider: "mtn",
    note: "Refund for order 1a2b3c4d: sold out before your payment of K500.00 arrived",
    status: "PROPOSED" as const,
    decisionNote: null,
    failureReason: null,
    createdAt: "2026-12-16T08:00:00Z",
  };

  it("explains each reason in the reviewer's own words, and what approving will do", () => {
    const underpaid = describeRefund({ ...base, reason: "UNDERPAYMENT" });
    expect(underpaid.headline).toMatch(/paid less than/i);
    expect(underpaid.outcome).toMatch(/no tickets/i);

    const excess = describeRefund({ ...base, reason: "OVERPAYMENT_EXCESS" });
    expect(excess.headline).toMatch(/paid more than/i);
    expect(excess.outcome).toMatch(/keeps? (their )?tickets/i);

    const soldOut = describeRefund({ ...base, reason: "LATE_NO_STOCK" });
    expect(soldOut.headline).toMatch(/sold out/i);
  });

  it("says a decision is waiting only while it is proposed, and never for one already decided", () => {
    expect(describeRefund({ ...base, reason: "UNDERPAYMENT" }).awaitingDecision).toBe(true);
    for (const status of ["SUBMITTING", "SUBMITTED", "SUCCEEDED", "REJECTED", "UNKNOWN", "FAILED"] as const) {
      expect(describeRefund({ ...base, reason: "UNDERPAYMENT", status }).awaitingDecision, status).toBe(false);
    }
  });

  it("offers a second attempt only on a failed refund, where the money came back to us", () => {
    expect(describeRefund({ ...base, reason: "UNDERPAYMENT", status: "FAILED" }).canRepropose).toBe(true);
    for (const status of ["PROPOSED", "SUBMITTED", "SUCCEEDED", "REJECTED", "UNKNOWN"] as const) {
      expect(describeRefund({ ...base, reason: "UNDERPAYMENT", status }).canRepropose, status).toBe(false);
    }
  });

  it("flags the statuses a person must chase, so they are not mistaken for finished work", () => {
    expect(describeRefund({ ...base, reason: "UNDERPAYMENT", status: "UNKNOWN" }).needsAttention).toBe(true);
    expect(describeRefund({ ...base, reason: "UNDERPAYMENT", status: "FAILED" }).needsAttention).toBe(true);
    expect(describeRefund({ ...base, reason: "UNDERPAYMENT", status: "SUCCEEDED" }).needsAttention).toBe(false);
  });

  it("shows the amount as money and keeps the payer's note verbatim", () => {
    const described = describeRefund({ ...base, reason: "LATE_NO_STOCK" });
    expect(described.amount.replace(/\s/g, " ")).toBe("K 500.00"); // Intl uses a no-break space
    expect(described.payerNote).toBe(base.note);
  });

  it("marks a repeat attempt so a reviewer knows an earlier one failed", () => {
    expect(describeRefund({ ...base, reason: "UNDERPAYMENT", attempt: 1 }).attemptLabel).toBeNull();
    expect(describeRefund({ ...base, reason: "UNDERPAYMENT", attempt: 3 }).attemptLabel).toBe("Attempt 3");
  });
});
