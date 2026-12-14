"use client";

import { createRelease } from "@/app/studio/actions";
import { FormMessage } from "./FormMessage";
import { useFormAction } from "./useFormAction";

export function NewReleaseForm({ artistId }: { readonly artistId: string }) {
  const { state, pending, formProps } = useFormAction(createRelease);
  return (
    <form {...formProps} className="studio-form">
      <input type="hidden" name="artistId" value={artistId} />
      <div className="field">
        <label htmlFor="release-title">Title</label>
        <input id="release-title" name="title" required maxLength={300} autoComplete="off" />
      </div>
      <fieldset className="field field--choices">
        <legend>Format</legend>
        {(["SINGLE", "EP", "ALBUM"] as const).map((type, index) => (
          <label key={type} className="choice">
            <input type="radio" name="type" value={type} defaultChecked={index === 0} />
            {type === "EP" ? "EP" : type.charAt(0) + type.slice(1).toLowerCase()}
          </label>
        ))}
      </fieldset>
      <div className="field">
        <label htmlFor="release-territories">Where it can be streamed</label>
        <input id="release-territories" name="territories" defaultValue="ZM" required aria-describedby="territories-hint" autoComplete="off" />
        <p id="territories-hint" className="hint">Two-letter country codes separated by commas, for example ZM, MW, ZW.</p>
      </div>
      <button type="submit" className="button button--copper" disabled={pending}>{pending ? "Creating…" : "Start a draft"}</button>
      <FormMessage state={state} />
    </form>
  );
}
