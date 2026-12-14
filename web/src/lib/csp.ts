export interface CspOptions {
  readonly nonce: string;
  /** Origin serving audio segments and artwork. */
  readonly cdnOrigin: string;
  /** Origin of presigned storage URLs: the browser PUTs artist uploads there directly (the API never relays bytes). */
  readonly uploadOrigin: string;
  readonly isDev: boolean;
  /** Adds upgrade-insecure-requests; off only for plain-HTTP local runs. */
  readonly secure?: boolean;
}

/**
 * Nonce-based Content-Security-Policy: no 'unsafe-inline' for scripts or styles (Next.js applies the nonce to its own
 * inline scripts and styles). Media and artwork come only from the CDN; hls.js fetches segments with XHR, so the CDN
 * is also a connect-src, as is the upload origin. Development adds 'unsafe-eval' for React's debugging only.
 */
export function buildCsp({ nonce, cdnOrigin, uploadOrigin, isDev, secure = !isDev }: CspOptions): string {
  const connect = [...new Set(["'self'", cdnOrigin, uploadOrigin])];
  const directives: Record<string, string[]> = {
    "default-src": ["'self'"],
    "script-src": ["'self'", `'nonce-${nonce}'`, "'strict-dynamic'", ...(isDev ? ["'unsafe-eval'"] : [])],
    "style-src": ["'self'", `'nonce-${nonce}'`],
    "img-src": ["'self'", "data:", cdnOrigin],
    "media-src": ["'self'", "blob:", cdnOrigin],
    "connect-src": [...connect, ...(isDev ? ["ws:"] : [])],
    "font-src": ["'self'"],
    "frame-ancestors": ["'none'"],
    "form-action": ["'self'"],
    "base-uri": ["'self'"],
    "object-src": ["'none'"],
  };
  const policy = Object.entries(directives).map(([name, values]) => `${name} ${values.join(" ")}`);
  if (secure) policy.push("upgrade-insecure-requests");
  return policy.join("; ");
}
