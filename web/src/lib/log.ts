import "server-only";

type Level = "info" | "warn" | "error";

/** Field names never written to logs, whatever a caller passes. */
const REDACTED = new Set(["accessToken", "refreshToken", "token", "code", "codeVerifier", "authorization", "cookie", "password", "secret", "edgeSecret", "previousEdgeSecret", "sessionSecret"]);

/**
 * Structured JSON-lines logging to stderr for the platform's log shipper. Values under sensitive keys are redacted,
 * so tokens, auth codes and cookies cannot leak through a careless call site.
 */
export function log(level: Level, message: string, fields: Record<string, unknown> = {}): void {
  const safe = Object.fromEntries(Object.entries(fields).map(([k, v]) => [k, REDACTED.has(k) ? "[redacted]" : v]));
  process.stderr.write(`${JSON.stringify({ ts: new Date().toISOString(), level, message, ...safe })}\n`);
}
