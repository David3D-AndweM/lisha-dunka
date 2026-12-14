import "server-only";
import { getIronSession, type SessionOptions } from "iron-session";
import { cookies } from "next/headers";
import { config } from "@/lib/config";

/**
 * Server-side session (BFF). Tokens live in an encrypted, httpOnly, SameSite=Lax cookie and are never exposed to
 * browser JavaScript. If token size ever approaches the 4 KB cookie limit, move them to a server-side store keyed
 * by a session id; the shape of this module stays the same.
 */
export interface SessionData {
  accessToken?: string;
  refreshToken?: string;
  /** Epoch milliseconds. */
  expiresAt?: number;
  displayName?: string;
}

/** Short-lived login transaction: PKCE verifier, state and nonce, bound to the browser that started login. */
export interface LoginTransaction {
  codeVerifier?: string;
  state?: string;
  nonce?: string;
  returnTo?: string;
}

const SESSION_COOKIE = "lisha_session";
const LOGIN_COOKIE = "lisha_login";

function options(name: string, maxAgeSeconds: number): SessionOptions {
  const cfg = config();
  return {
    cookieName: name,
    password: cfg.sessionSecret,
    ttl: maxAgeSeconds,
    cookieOptions: { httpOnly: true, secure: cfg.isProduction, sameSite: "lax", path: "/" },
  };
}

export async function session() {
  return getIronSession<SessionData>(await cookies(), options(SESSION_COOKIE, 60 * 60 * 24 * 14));
}

export async function loginTransaction() {
  return getIronSession<LoginTransaction>(await cookies(), options(LOGIN_COOKIE, 600));
}

export { safeReturnTo } from "./return-to";
