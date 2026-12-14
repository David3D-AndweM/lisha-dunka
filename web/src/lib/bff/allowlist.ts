/**
 * The only API operations a browser may reach through the BFF proxy. Everything else is refused before any
 * token is attached, so a compromised page cannot drive finance, review or admin endpoints with a listener session.
 */
export type HttpMethod = "GET" | "POST" | "PUT" | "PATCH" | "DELETE";

interface Rule {
  readonly method: HttpMethod;
  readonly pattern: RegExp;
}

const UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

const RULES: readonly Rule[] = [
  { method: "POST", pattern: new RegExp(`^playback-sessions$`) },
  { method: "POST", pattern: new RegExp(`^playback-sessions/${UUID}/evidence$`) },
  { method: "PUT", pattern: new RegExp(`^me/likes/${UUID}$`) },
  { method: "DELETE", pattern: new RegExp(`^me/likes/${UUID}$`) },
  { method: "GET", pattern: new RegExp(`^me/likes$`) },
  { method: "PUT", pattern: new RegExp(`^me/follows/${UUID}$`) },
  { method: "DELETE", pattern: new RegExp(`^me/follows/${UUID}$`) },
  { method: "POST", pattern: new RegExp(`^playlists$`) },
  { method: "PATCH", pattern: new RegExp(`^playlists/${UUID}$`) },
  { method: "POST", pattern: new RegExp(`^playlists/${UUID}/items$`) },
  { method: "DELETE", pattern: new RegExp(`^playlists/${UUID}/items/\\d{1,5}$`) },
];

/** True if [method] on [path] (relative to /api/v1, no leading slash, no query) may be proxied. */
export function isAllowed(method: string, path: string): method is HttpMethod {
  if (path.includes("..") || path.includes("//") || path.startsWith("/")) return false;
  return RULES.some((rule) => rule.method === method && rule.pattern.test(path));
}
