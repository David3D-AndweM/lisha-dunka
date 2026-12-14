const RETRY_AFTER_SECONDS = /^\d{1,5}$/;

/**
 * Headers the BFF passes from the API to the browser: an allow-list, so upstream cookies or internal headers never
 * leak. Retry-After (sent with 429) is forwarded only in its delta-seconds form.
 */
export function responseHeadersFrom(upstream: Headers): Record<string, string> {
  const retryAfter = upstream.get("retry-after");
  return {
    "Content-Type": upstream.get("content-type") ?? "application/json",
    "Cache-Control": "no-store",
    ...(retryAfter && RETRY_AFTER_SECONDS.test(retryAfter) ? { "Retry-After": retryAfter } : {}),
  };
}
