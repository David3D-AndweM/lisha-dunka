import { NextResponse, type NextRequest } from "next/server";
import { client, oidcConfiguration, redirectUri } from "@/lib/auth/oidc";
import { loginTransaction, safeReturnTo } from "@/lib/auth/session";

/** Starts authorization-code + PKCE (S256) with state and nonce bound to this browser. */
export async function GET(request: NextRequest) {
  const oidc = await oidcConfiguration();
  const tx = await loginTransaction();
  tx.codeVerifier = client.randomPKCECodeVerifier();
  tx.state = client.randomState();
  tx.nonce = client.randomNonce();
  tx.returnTo = safeReturnTo(request.nextUrl.searchParams.get("returnTo"));
  await tx.save();

  const url = client.buildAuthorizationUrl(oidc, {
    redirect_uri: redirectUri(),
    scope: "openid profile",
    code_challenge: await client.calculatePKCECodeChallenge(tx.codeVerifier),
    code_challenge_method: "S256",
    state: tx.state,
    nonce: tx.nonce,
  });
  return NextResponse.redirect(url, { headers: { "Cache-Control": "no-store" } });
}
