"use client";

import { useId, useState } from "react";
import { decideRefund, reproposeRefund } from "@/app/finance/refunds/actions";
import { FormMessage } from "@/components/studio/FormMessage";
import { useFormAction } from "@/components/studio/useFormAction";
import { describeRefund, type Refund } from "@/lib/finance/refunds";

interface RefundCardProps {
  readonly refund: Refund;
}

const timestamp = new Intl.DateTimeFormat("en-ZM", { day: "numeric", month: "short", hour: "2-digit", minute: "2-digit", timeZone: "UTC" });

/**
 * One refund, and the decision it is waiting for. Approving moves real money, so the amount and what approving does
 * are stated before the buttons, and the reason the reviewer types is required by this form, the Server Action and
 * the API. A decided refund shows what was decided and by what note, with no buttons to press again.
 */
export function RefundCard({ refund }: RefundCardProps) {
  const described = describeRefund(refund);
  const decision = useFormAction(decideRefund);
  const retry = useFormAction(reproposeRefund);
  const noteId = useId();
  const [note, setNote] = useState("");
  const active = described.awaitingDecision ? decision : retry;
  const actionable = described.awaitingDecision || described.canRepropose;

  return (
    <article className={`refund${described.needsAttention ? " refund--attention" : ""}`} aria-labelledby={`refund-${refund.id}`}>
      <header className="refund__head">
        <p className="refund__amount" id={`refund-${refund.id}`}>{described.amount}</p>
        <p className="refund__headline">{described.headline}</p>
        <p className="refund__meta">
          <span className={`refund__status refund__status--${refund.status.toLowerCase()}`}>{described.statusLabel}</span>
          {described.attemptLabel ? <span className="refund__attempt">{described.attemptLabel}</span> : null}
          <span>via {refund.provider}</span>
          <time dateTime={refund.createdAt}>{timestamp.format(new Date(refund.createdAt))}</time>
        </p>
      </header>

      <p className="refund__outcome">{described.outcome}</p>

      <div className="refund__quote">
        <p className="refund__quote-label">What the payer sees</p>
        <p className="refund__quote-text">{described.payerNote}</p>
      </div>

      {refund.failureReason ? (
        <p className="refund__problem">
          <span className="visually-hidden">Problem: </span>
          {refund.failureReason}
        </p>
      ) : null}

      {refund.decisionNote ? (
        <p className="refund__decided">
          <span className="refund__quote-label">Decision</span> {refund.decisionNote}
        </p>
      ) : null}

      {actionable ? (
        <form {...active.formProps} className="refund__form">
          <input type="hidden" name="refundId" value={refund.id} />
          <label htmlFor={noteId}>Why are you deciding this?</label>
          <textarea
            id={noteId}
            name="note"
            rows={2}
            maxLength={500}
            required
            value={note}
            onChange={(event) => setNote(event.target.value)}
            placeholder="Recorded against your name, and kept with the payment"
          />
          <div className="refund__buttons">
            {described.awaitingDecision ? (
              <>
                <button type="submit" name="approve" value="true" className="button button--primary" disabled={active.pending}>
                  {active.pending ? "Working…" : `Approve ${described.amount}`}
                </button>
                <button type="submit" name="approve" value="false" className="button button--quiet" disabled={active.pending}>
                  Decline
                </button>
              </>
            ) : (
              <button type="submit" className="button button--primary" disabled={active.pending}>
                {active.pending ? "Working…" : "Try again"}
              </button>
            )}
          </div>
          <FormMessage state={active.state} success={described.awaitingDecision ? "Decision recorded." : "Proposed again for a decision."} />
        </form>
      ) : (
        <FormMessage state={active.state} />
      )}
    </article>
  );
}
