import type { ActionResult } from "@/lib/studio/errors";

interface FormMessageProps {
  readonly state: ActionResult<unknown>;
  /** Shown after a successful submission; omit for forms that navigate away. */
  readonly success?: string;
}

/**
 * Announces an action's outcome: errors assertively with any details, success politely. Both live regions stay
 * mounted and only their text changes: screen readers often miss a region that appears together with its message.
 */
export function FormMessage({ state, success }: FormMessageProps) {
  const failure = state.ok ? null : state;
  return (
    <>
      <p className="form-message form-message--ok" role="status">{state.ok && success ? success : ""}</p>
      <div className="form-message form-message--error" role="alert">
        {failure?.message ? <p>{failure.message}</p> : null}
        {failure?.message && failure.details?.length ? <ul>{failure.details.map((detail) => <li key={detail}>{detail}</li>)}</ul> : null}
      </div>
    </>
  );
}
