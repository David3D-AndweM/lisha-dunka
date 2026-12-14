/**
 * CSRF defence for cookie-authenticated BFF mutations: the request must carry an Origin (or, failing that, a
 * Referer) whose origin equals the app's own. Combined with SameSite=Lax session cookies this blocks cross-site
 * form posts and fetches. Safe methods are not checked because they must not change state.
 */
const SAFE = new Set(["GET", "HEAD", "OPTIONS"]);

export function isSameOriginRequest(method: string, headers: Headers, appOrigin: string): boolean {
  if (SAFE.has(method.toUpperCase())) return true;
  const source = headers.get("origin") ?? originOf(headers.get("referer"));
  return source !== null && source === appOrigin;
}

function originOf(url: string | null): string | null {
  if (!url) return null;
  try {
    return new URL(url).origin;
  } catch {
    return null;
  }
}
