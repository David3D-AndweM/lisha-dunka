// Reference CDN edge verifier for Lisha Dunka playback grants (TDS §9.2, INV-04).
//
// Request shapes:  /g/{grant}/recordings/{recordingId}/{assetId}/{quality}/{file}   (grant required)
//                  /artwork/{releaseId}/{artworkId}/{edge}.jpg                       (public cover art)
// The grant is a path prefix so HLS segment URLs (relative to the manifest) carry it automatically.
// On success the edge fetches `originPath` from the private media origin and caches on originPath (never on the
// grant), so one cached object serves every authorized listener.
//
// Portable WebCrypto: runs on Cloudflare Workers, Deno, and Node 18+. The token format is a contract with
// backend PlaybackGrantSigner, pinned by grant-test-vectors.json on both sides.

const encoder = new TextEncoder();
const QUALITIES = new Set(['LOW', 'STANDARD', 'HIGH']);
const UUID = '[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}';
const ARTWORK_PATH = new RegExp(`^/artwork/${UUID}/${UUID}/(1000|640|300|64)\\.jpg$`);
const ORIGIN_PATH = new RegExp(`^recordings/(${UUID})/(${UUID})/(low|standard|high)/(index\\.m3u8|seg_\\d{5}\\.ts)$`);

function base64UrlDecode(value) {
  if (!/^[A-Za-z0-9_-]+$/.test(value)) return null;
  const padded = value.replace(/-/g, '+').replace(/_/g, '/') + '='.repeat((4 - (value.length % 4)) % 4);
  try {
    return Uint8Array.from(atob(padded), (c) => c.charCodeAt(0));
  } catch {
    return null;
  }
}

async function hmacKey(secret) {
  return crypto.subtle.importKey('raw', encoder.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, ['verify']);
}

/** Verifies a grant token. Returns its claims, or null if it is malformed, forged or expired. */
export async function verifyGrant(token, secret, nowSeconds) {
  const parts = token.split('.');
  if (parts.length !== 3 || parts[0] !== 'v1') return null;
  const payloadBytes = base64UrlDecode(parts[1]);
  const signature = base64UrlDecode(parts[2]);
  if (!payloadBytes || !signature) return null;

  // crypto.subtle.verify compares in constant time.
  const valid = await crypto.subtle.verify('HMAC', await hmacKey(secret), signature, payloadBytes);
  if (!valid) return null;

  const fields = new TextDecoder().decode(payloadBytes).split('|');
  if (fields.length !== 4) return null;
  const [sessionId, recordingId, quality, exp] = fields;
  const expiresAt = Number(exp);
  if (!QUALITIES.has(quality) || !Number.isSafeInteger(expiresAt) || nowSeconds >= expiresAt) return null;
  return { sessionId, recordingId, quality, expiresAt };
}

/**
 * Authorizes one edge request path. Returns { ok: true, originPath } or { ok: false, status }.
 * The path's recording and quality must match the grant, so a grant for one track or quality cannot fetch another.
 */
export async function authorize(pathname, secret, nowSeconds) {
  // Cover artwork derivatives are public catalogue imagery: no grant, but only the exact derivative files.
  const artwork = ARTWORK_PATH.exec(pathname);
  if (artwork) return { ok: true, originPath: pathname.slice(1) };
  const match = /^\/g\/([^/]+)\/(.+)$/.exec(pathname);
  if (!match) return { ok: false, status: 404 };
  const [, token, originPath] = match;
  const claims = await verifyGrant(token, secret, nowSeconds);
  if (!claims) return { ok: false, status: 403 };

  const path = ORIGIN_PATH.exec(originPath);
  if (!path || path[1] !== claims.recordingId || path[3].toUpperCase() !== claims.quality) return { ok: false, status: 403 };
  return { ok: true, originPath };
}

/** Example Cloudflare Worker handler. Requires env.GRANT_SECRET and env.MEDIA_ORIGIN (private origin base URL). */
export default {
  async fetch(request, env) {
    if (request.method !== 'GET' && request.method !== 'HEAD') return new Response(null, { status: 405 });
    const url = new URL(request.url);
    const result = await authorize(url.pathname, env.GRANT_SECRET, Math.floor(Date.now() / 1000));
    if (!result.ok) return new Response(null, { status: result.status });
    const origin = new URL(result.originPath, env.MEDIA_ORIGIN.endsWith('/') ? env.MEDIA_ORIGIN : `${env.MEDIA_ORIGIN}/`);
    // Cache on the origin URL (no grant), so authorization never fragments the cache.
    return fetch(origin.toString(), { method: request.method, cf: { cacheEverything: true, cacheKey: origin.toString() } });
  },
};
