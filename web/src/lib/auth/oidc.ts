import "server-only";
import * as client from "openid-client";
import { config } from "@/lib/config";

/**
 * OpenID Connect authorization-code flow with PKCE (S256), run on the server (BFF). A client secret is used when
 * configured (confidential client); otherwise the client is public and protected by PKCE alone.
 */
let discovered: Promise<client.Configuration> | undefined;

export function oidcConfiguration(): Promise<client.Configuration> {
  discovered ??= (async () => {
    const cfg = config();
    const auth = cfg.oidcClientSecret ? client.ClientSecretPost(cfg.oidcClientSecret) : client.None();
    const options = cfg.isProduction ? undefined : { execute: [client.allowInsecureRequests] };
    return client.discovery(new URL(cfg.oidcIssuer), cfg.oidcClientId, undefined, auth, options);
  })().catch((error: unknown) => {
    discovered = undefined; // retry discovery on the next request rather than caching a failure
    throw error;
  });
  return discovered;
}

export function redirectUri(): string {
  return `${config().appBaseUrl}/auth/callback`;
}

export interface TokenSet {
  accessToken: string;
  refreshToken: string | undefined;
  expiresAt: number;
  displayName: string | undefined;
}

export function toTokenSet(tokens: client.TokenEndpointResponse & client.TokenEndpointResponseHelpers, now: number): TokenSet {
  const claims = tokens.claims();
  const name = typeof claims?.name === "string" ? claims.name : typeof claims?.preferred_username === "string" ? claims.preferred_username : undefined;
  return {
    accessToken: tokens.access_token,
    refreshToken: tokens.refresh_token,
    expiresAt: now + (tokens.expiresIn() ?? 300) * 1000,
    displayName: name,
  };
}

export { client };
