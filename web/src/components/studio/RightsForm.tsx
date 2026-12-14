"use client";

import { useId, useState } from "react";
import { proposeRights } from "@/app/studio/actions";
import { basisPointsOf, formatBasisPoints, TOTAL_BASIS_POINTS } from "@/lib/studio/schemas";
import { FormMessage } from "./FormMessage";
import { useFormAction } from "./useFormAction";

interface Party {
  readonly id: string;
  readonly displayName: string;
}

interface RightsFormProps {
  readonly releaseId: string;
  readonly recordingId: string;
  readonly trackTitle: string;
  readonly parties: readonly Party[];
  readonly defaultTerritories: string;
}

interface Row {
  readonly key: number;
  readonly percent: string;
}

/**
 * Proposes who is owed what for one recording. The running total is shown as the artist types; the server and API
 * still enforce "exactly 100%" because the client can be bypassed. Nothing defaults the uploader to 100% (BP-02).
 */
export function RightsForm({ releaseId, recordingId, trackTitle, parties, defaultTerritories }: RightsFormProps) {
  const { state, pending, formProps } = useFormAction(proposeRights);
  const [rows, setRows] = useState<readonly Row[]>([{ key: 0, percent: "" }]);
  const totalId = useId();
  // A successful proposal starts the next one from a single blank row (adjusting state during render, per React docs).
  const [handled, setHandled] = useState(state);
  if (handled !== state) {
    setHandled(state);
    if (state.ok) setRows([{ key: 0, percent: "" }]);
  }
  const total = rows.reduce((sum, row) => sum + (basisPointsOf(row.percent) ?? 0), 0);
  const prefix = `rights-${recordingId}`;

  if (parties.length === 0) return <p className="hint">Add a payee first, then propose how earnings from this track are split.</p>;

  return (
    <form {...formProps} className="studio-form" aria-label={`Propose rights split for ${trackTitle}`}>
      <input type="hidden" name="releaseId" value={releaseId} />
      <input type="hidden" name="recordingId" value={recordingId} />
      <fieldset className="splits">
        <legend>Earnings split</legend>
        {rows.map((row, index) => (
          <div key={row.key} className="splits__row">
            <label htmlFor={`${prefix}-party-${row.key}`} className="visually-hidden">Payee {index + 1}</label>
            <select id={`${prefix}-party-${row.key}`} name="partyId" defaultValue="" required>
              <option value="" disabled>Choose payee</option>
              {parties.map((party) => <option key={party.id} value={party.id}>{party.displayName}</option>)}
            </select>
            <label htmlFor={`${prefix}-percent-${row.key}`} className="visually-hidden">Share for payee {index + 1}, percent</label>
            <span className="splits__percent">
              <input
                id={`${prefix}-percent-${row.key}`}
                name="percent"
                inputMode="decimal"
                required
                value={row.percent}
                aria-describedby={totalId}
                onChange={(event) => {
                  const percent = event.currentTarget.value;
                  setRows((current) => current.map((r) => (r.key === row.key ? { ...r, percent } : r)));
                }}
              />
              <span aria-hidden="true">%</span>
            </span>
            {rows.length > 1 ? (
              <button type="button" className="link-button" aria-label={`Remove payee ${index + 1}`}
                onClick={() => setRows((current) => current.filter((r) => r.key !== row.key))}>Remove</button>
            ) : null}
          </div>
        ))}
        <p id={totalId} className={`splits__total${total === TOTAL_BASIS_POINTS ? " splits__total--ok" : ""}`} aria-live="polite">
          Total {formatBasisPoints(total)} of 100%
        </p>
        {rows.length < Math.min(parties.length, 50) ? (
          <button type="button" className="link-button"
            onClick={() => setRows((current) => [...current, { key: Math.max(...current.map((r) => r.key)) + 1, percent: "" }])}>
            Add another payee
          </button>
        ) : null}
      </fieldset>
      <div className="field">
        <label htmlFor={`${prefix}-territories`}>Territories</label>
        <input id={`${prefix}-territories`} name="territories" defaultValue={defaultTerritories} required autoComplete="off" />
      </div>
      <div className="field">
        <label htmlFor={`${prefix}-from`}>Effective from</label>
        <input id={`${prefix}-from`} name="effectiveFrom" type="date" required />
      </div>
      <div className="field">
        <label htmlFor={`${prefix}-evidence`}>Evidence reference</label>
        <input id={`${prefix}-evidence`} name="evidenceRef" required maxLength={500} aria-describedby={`${prefix}-evidence-hint`} autoComplete="off" />
        <p id={`${prefix}-evidence-hint`} className="hint">Contract number or split-sheet reference the rights team can verify.</p>
      </div>
      <button type="submit" className="button button--copper" disabled={pending}>{pending ? "Sending…" : "Send for rights review"}</button>
      <FormMessage state={state} success="Sent. A rights reviewer will check it against your evidence." />
    </form>
  );
}
