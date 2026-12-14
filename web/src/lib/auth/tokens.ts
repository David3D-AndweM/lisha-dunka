import "server-only";
import type { IronSession } from "iron-session";
import { client, oidcConfiguration, toTokenSet } from "@/lib/auth/oidc";
import type { SessionData } from "@/lib/auth/session";

/** Refresh this long before expiry, so a token never expires mid-request. */
const REFRESH_MARGIN_MS = 30_000;

export function needsRefresh(s: SessionData, now: number): boolean {
  return Boolean(s.refreshToken) && (s.expiresAt === undefined || s.expiresAt - REFRESH_MARGIN_MS <= now);
}

/**
 * Keeps the session's access token fresh. Must be called where cookies can be written (route handlers, the
 * request proxy). A failed refresh ends the session rather than retrying with a dead token.
 */
export async function ensureFreshSession(s: IronSession<SessionData>, now = Date.now()): Promise<"fresh" | "refreshed" | "ended" | "anonymous"> {
  if (!s.accessToken) return "anonymous";
  if (!needsRefresh(s, now)) return "fresh";
  try {
    const tokens = await client.refreshTokenGrant(await oidcConfiguration(), s.refreshToken as string);
    const set = toTokenSet(tokens, now);
    s.accessToken = set.accessToken;
    s.refreshToken = set.refreshToken ?? s.refreshToken;
    s.expiresAt = set.expiresAt;
    await s.save();
    return "refreshed";
  } catch {
    s.destroy();
    return "ended";
  }
}
