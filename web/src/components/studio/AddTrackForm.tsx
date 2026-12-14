"use client";

import { addRecording } from "@/app/studio/actions";
import { FormMessage } from "./FormMessage";
import { useFormAction } from "./useFormAction";

export function AddTrackForm({ releaseId, nextTrackNumber }: { readonly releaseId: string; readonly nextTrackNumber: number }) {
  const { state, pending, formProps } = useFormAction(addRecording);
  return (
    <form {...formProps} className="studio-form studio-form--row" aria-label="Add a track">
      <input type="hidden" name="releaseId" value={releaseId} />
      <div className="field field--narrow">
        <label htmlFor="track-number">No.</label>
        <input id="track-number" name="trackNumber" inputMode="numeric" pattern="[0-9]{1,3}" required defaultValue={nextTrackNumber} key={nextTrackNumber} />
      </div>
      <div className="field field--grow">
        <label htmlFor="track-title">Track title</label>
        <input id="track-title" name="title" required maxLength={300} autoComplete="off" />
      </div>
      <div className="field">
        <label htmlFor="track-isrc">ISRC <span className="optional">(optional)</span></label>
        <input id="track-isrc" name="isrc" maxLength={15} autoComplete="off" spellCheck={false} />
      </div>
      <button type="submit" className="button button--copper" disabled={pending}>{pending ? "Adding…" : "Add track"}</button>
      <FormMessage state={state} success="Track added. Upload its audio below." />
    </form>
  );
}
