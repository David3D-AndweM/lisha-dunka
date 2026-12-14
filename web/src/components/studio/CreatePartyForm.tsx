"use client";

import { createParty } from "@/app/studio/actions";
import { FormMessage } from "./FormMessage";
import { useFormAction } from "./useFormAction";

/** Payees are people or companies owed a share; linking one to yourself is how your statements find you. */
export function CreatePartyForm({ releaseId, hasSelf }: { readonly releaseId: string; readonly hasSelf: boolean }) {
  const { state, pending, formProps } = useFormAction(createParty);
  return (
    <form {...formProps} className="studio-form studio-form--row" aria-label="Add a payee">
      <input type="hidden" name="releaseId" value={releaseId} />
      <div className="field field--grow">
        <label htmlFor="party-name">Payee name</label>
        <input id="party-name" name="displayName" required maxLength={200} autoComplete="off" />
      </div>
      {hasSelf ? null : (
        <label className="choice">
          <input type="checkbox" name="linkToMe" defaultChecked />
          This is me
        </label>
      )}
      <button type="submit" className="link-button" disabled={pending}>{pending ? "Adding…" : "Add payee"}</button>
      <FormMessage state={state} success="Payee added." />
    </form>
  );
}
