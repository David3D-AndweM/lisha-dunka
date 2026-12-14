"use client";

import { createArtist } from "@/app/studio/actions";
import { FormMessage } from "./FormMessage";
import { useFormAction } from "./useFormAction";

export function CreateArtistForm() {
  const { state, pending, formProps } = useFormAction(createArtist);
  return (
    <form {...formProps} className="studio-form studio-form--inline" aria-describedby="create-artist-hint">
      <label htmlFor="artist-name">Artist or band name</label>
      <input id="artist-name" name="name" required maxLength={200} autoComplete="off" />
      <button type="submit" className="button button--copper" disabled={pending}>{pending ? "Creating…" : "Create artist profile"}</button>
      <p id="create-artist-hint" className="hint">You become the profile owner and can invite a manager later.</p>
      <FormMessage state={state} />
    </form>
  );
}
