/** Outcome of a studio Server Action, safe to serialize to the browser. */
export type ActionResult<T = undefined> =
  | { readonly ok: true; readonly data: T }
  | { readonly ok: false; readonly message: string; readonly details?: readonly string[] };

export const idle = { ok: false, message: "" } as const satisfies ActionResult<never>;

interface ApiErrorLike {
  readonly code?: unknown;
  readonly message?: unknown;
  readonly details?: unknown;
}

const GENERIC: Readonly<Record<string, string>> = {
  UNAUTHENTICATED: "Your session has ended. Sign in again to continue.",
  FORBIDDEN: "You don't have access to this artist's catalogue.",
  NOT_FOUND: "That item no longer exists.",
  RATE_LIMITED: "Too many requests. Wait a moment and try again.",
  DEPENDENCY_UNAVAILABLE: "A service we depend on is unavailable. Try again shortly.",
};

/**
 * Turns the API error envelope into what the artist sees. Validation and conflict messages from the API are written
 * for people (e.g. publication gates) and are shown with their details; everything else gets a fixed message so no
 * internal text leaks through. Status is the fallback when the body is not the documented envelope.
 */
export function messageFor(status: number, body: unknown): ActionResult<never> {
  const error = (typeof body === "object" && body !== null ? body : {}) as ApiErrorLike;
  const code = typeof error.code === "string" ? error.code : statusCode(status);
  if (code === "VALIDATION_FAILED" || code === "CONFLICT") {
    const message = typeof error.message === "string" && error.message.length <= 300 ? error.message : "The request could not be completed.";
    return { ok: false, message, details: detailsOf(error.details) };
  }
  return { ok: false, message: GENERIC[code] ?? "Something went wrong. Try again." };
}

function statusCode(status: number): string {
  if (status === 401) return "UNAUTHENTICATED";
  if (status === 403) return "FORBIDDEN";
  if (status === 404) return "NOT_FOUND";
  if (status === 409) return "CONFLICT";
  if (status === 400 || status === 422) return "VALIDATION_FAILED";
  if (status === 429) return "RATE_LIMITED";
  if (status === 502 || status === 503 || status === 504) return "DEPENDENCY_UNAVAILABLE";
  return "INTERNAL";
}

function detailsOf(details: unknown): string[] | undefined {
  if (typeof details !== "object" || details === null) return undefined;
  const values = Object.values(details as Record<string, unknown>).filter((v): v is string => typeof v === "string" && v.length <= 300);
  return values.length > 0 ? values.slice(0, 20) : undefined;
}
