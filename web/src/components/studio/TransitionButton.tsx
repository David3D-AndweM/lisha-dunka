"use client";

import { transitionRelease } from "@/app/studio/actions";
import { FormMessage } from "./FormMessage";
import { useFormAction } from "./useFormAction";

interface TransitionButtonProps {
  readonly releaseId: string;
  readonly transition: "submit-review" | "reopen";
  readonly label: string;
  readonly disabled?: boolean;
  readonly describedBy?: string;
}

export function TransitionButton({ releaseId, transition, label, disabled = false, describedBy }: TransitionButtonProps) {
  const { state, pending, formProps } = useFormAction(transitionRelease);
  return (
    <form {...formProps} className="transition">
      <input type="hidden" name="releaseId" value={releaseId} />
      <input type="hidden" name="transition" value={transition} />
      <button type="submit" className="button button--copper" disabled={disabled || pending} aria-describedby={describedBy}>
        {pending ? "Working…" : label}
      </button>
      <FormMessage state={state} />
    </form>
  );
}
