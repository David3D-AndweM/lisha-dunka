import { NextResponse, type NextRequest } from "next/server";
import { client, oidcConfiguration, toTokenSet } from "@/lib/auth/oidc";
import { loginTransaction, session } from "@/lib/auth/session";
import { config } from "@/lib/config";
import { log } from "@/lib/log";

/**
 * Completes login: validates state, nonce and the PKCE verifier through openid-client, then stores tokens in the
 * encrypted session cookie. The transaction cookie is single-use.
 */
export async function GET(request: NextRequest) {
  const cfg = config();
  const tx = await loginTransaction();
  const { codeVerifier, state, nonce } = tx;
  const returnTo = tx.returnTo ?? "/";
  tx.destroy();
  if (!codeVerifier || !state || !nonce) return NextResponse.redirect(new URL("/?login=expired", cfg.appBaseUrl));

  // Use the public URL (not the internal one behind a proxy) so redirect_uri matches what the IdP saw.
  const callbackUrl = new URL(`${request.nextUrl.pathname}${request.nextUrl.search}`, cfg.appBaseUrl);
  try {
    const tokens = await client.authorizationCodeGrant(await oidcConfiguration(), callbackUrl, {
      pkceCodeVerifier: codeVerifier,
      expectedState: state,
      expectedNonce: nonce,
      idTokenExpected: true,
    });
    const set = toTokenSet(tokens, Date.now());
    const s = await session();
    s.accessToken = set.accessToken;
    s.refreshToken = set.refreshToken;
    s.expiresAt = set.expiresAt;
    s.displayName = set.displayName;
    await s.save();
    return NextResponse.redirect(new URL(returnTo, cfg.appBaseUrl), { headers: { "Cache-Control": "no-store" } });
  } catch (error) {
    log("warn", "OIDC callback rejected", { reason: error instanceof Error ? error.message : "unknown" });
    return NextResponse.redirect(new URL("/?login=failed", cfg.appBaseUrl));
  }
}
