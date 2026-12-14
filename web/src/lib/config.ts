import { timingSafeEqual } from "node:crypto";
import { isIP } from "node:net";

/**
 * Server configuration, validated once. Missing or weak values stop the server rather than degrading silently.
 * Only ever imported from server code.
 */
export interface ServerConfig {
  readonly apiBaseUrl: string;
  readonly appBaseUrl: string;
  readonly oidcIssuer: string;
  readonly oidcClientId: string;
  readonly oidcClientSecret: string | null;
  readonly sessionSecret: string;
  readonly cdnOrigin: string;
  /** Base URL that artwork paths from the API are resolved against. */
  readonly cdnBaseUrl: string;
  /** Origin of presigned storage upload URLs; uploads to any other origin are refused. */
  readonly uploadOrigin: string;
  readonly territoryHeader: string;
  /**
   * Shared secret the trusted edge adds to requests it forwards (and the BFF adds to API calls). A territory header
   * arriving without it came from a client and is ignored (TDS: client-reported territory is untrusted).
   */
  readonly edgeSecret: string;
  /** Also accepted from the edge (never sent) while the secret is rotated; null outside a rotation. */
  readonly previousEdgeSecret: string | null;
  /** Only honoured outside production, where no trusted edge sets the territory header. */
  readonly devTerritory: string | null;
  readonly isProduction: boolean;
}

const MIN_SECRET_LENGTH = 32;
/** Header values travel as ASCII without surrounding whitespace; the API applies the same rule. */
const PRINTABLE_ASCII = /^[\x21-\x7E]+$/;

function edgeSecret(name: string, value: string): string {
  if (value.length < MIN_SECRET_LENGTH) throw new Error(`${name} must be at least ${MIN_SECRET_LENGTH} characters`);
  if (!PRINTABLE_ASCII.test(value)) throw new Error(`${name} must be printable ASCII with no whitespace`);
  return value;
}

function required(env: NodeJS.ProcessEnv, name: string): string {
  const value = env[name]?.trim();
  if (!value) throw new Error(`Missing required environment variable ${name}`);
  return value;
}

function url(env: NodeJS.ProcessEnv, name: string): string {
  const value = required(env, name);
  const parsed = new URL(value); // throws on malformed values
  return parsed.toString().replace(/\/$/, "");
}

export function parseConfig(env: NodeJS.ProcessEnv): ServerConfig {
  // Insecure local mode (plain-HTTP cookies and OIDC, development territory) exists only for running the
  // production build on a developer machine or in CI. It refuses to activate for any non-localhost origin.
  const insecureLocal = env.LISHA_WEB_INSECURE_LOCAL_MODE === "true";
  if (insecureLocal && new URL(required(env, "LISHA_WEB_BASE_URL")).hostname !== "localhost") {
    throw new Error("LISHA_WEB_INSECURE_LOCAL_MODE is only permitted when LISHA_WEB_BASE_URL is on localhost");
  }
  const isProduction = env.NODE_ENV === "production" && !insecureLocal;
  const sessionSecret = required(env, "LISHA_WEB_SESSION_SECRET");
  if (sessionSecret.length < MIN_SECRET_LENGTH) throw new Error(`LISHA_WEB_SESSION_SECRET must be at least ${MIN_SECRET_LENGTH} characters`);
  const currentEdgeSecret = edgeSecret("LISHA_EDGE_SECRET", required(env, "LISHA_EDGE_SECRET"));
  const previousValue = env.LISHA_EDGE_SECRET_PREVIOUS?.trim();
  const previousEdgeSecret = previousValue ? edgeSecret("LISHA_EDGE_SECRET_PREVIOUS", previousValue) : null;
  if (previousEdgeSecret === currentEdgeSecret) throw new Error("LISHA_EDGE_SECRET_PREVIOUS must differ from LISHA_EDGE_SECRET");
  const devTerritory = env.LISHA_WEB_DEV_TERRITORY?.trim().toUpperCase() ?? null;
  if (devTerritory !== null && !/^[A-Z]{2}$/.test(devTerritory)) throw new Error("LISHA_WEB_DEV_TERRITORY must be an ISO 3166-1 alpha-2 code");
  return {
    apiBaseUrl: url(env, "LISHA_API_BASE_URL"),
    appBaseUrl: url(env, "LISHA_WEB_BASE_URL"),
    oidcIssuer: url(env, "LISHA_OIDC_ISSUER"),
    oidcClientId: required(env, "LISHA_OIDC_CLIENT_ID"),
    oidcClientSecret: env.LISHA_OIDC_CLIENT_SECRET?.trim() || null,
    sessionSecret,
    cdnOrigin: new URL(url(env, "LISHA_CDN_BASE_URL")).origin,
    cdnBaseUrl: url(env, "LISHA_CDN_BASE_URL"),
    uploadOrigin: new URL(url(env, "LISHA_UPLOAD_ORIGIN")).origin,
    territoryHeader: env.LISHA_TERRITORY_HEADER?.trim() || "X-Lisha-Viewer-Country",
    edgeSecret: currentEdgeSecret,
    previousEdgeSecret,
    devTerritory: isProduction ? null : devTerritory,
    isProduction,
  };
}

let cached: ServerConfig | undefined;

export function config(): ServerConfig {
  cached ??= parseConfig(process.env);
  return cached;
}

export const EDGE_SECRET_HEADER = "X-Lisha-Edge-Secret";
export const CLIENT_ADDRESS_HEADER = "X-Lisha-Client-Address";

function matches(presented: Buffer, secret: string | null): boolean {
  if (secret === null) return false;
  const expected = Buffer.from(secret);
  return presented.length === expected.length && timingSafeEqual(presented, expected);
}

/** The current secret, or the previous one during a rotation. Both are always compared. */
function isEdgeSecret(presented: string | null, cfg: ServerConfig): boolean {
  if (presented === null) return false;
  const bytes = Buffer.from(presented);
  const current = matches(bytes, cfg.edgeSecret);
  const previous = matches(bytes, cfg.previousEdgeSecret);
  return current || previous;
}

/** The viewer's territory: the edge's header when the edge proves itself, else the development fallback. */
export function territoryFrom(headers: Headers, cfg: ServerConfig = config()): string | null {
  const value = isEdgeSecret(headers.get(EDGE_SECRET_HEADER), cfg) ? headers.get(cfg.territoryHeader)?.trim().toUpperCase() : undefined;
  if (value && /^[A-Z]{2}$/.test(value)) return value;
  return cfg.devTerritory;
}

/** The listener's IP address as the edge asserted it; null unless the edge proves itself and sends an IP literal. */
export function clientAddressFrom(headers: Headers, cfg: ServerConfig = config()): string | null {
  if (!isEdgeSecret(headers.get(EDGE_SECRET_HEADER), cfg)) return null;
  const value = headers.get(CLIENT_ADDRESS_HEADER)?.trim() ?? "";
  // isIP accepts IPv6 zone ids ("fe80::1%eth0"); a zone means nothing beyond this host and the API refuses it.
  return isIP(value) === 0 || value.includes("%") ? null : value;
}

export interface Viewer {
  readonly territory: string | null;
  readonly clientAddress: string | null;
}

/**
 * Headers asserting facts about the viewer to the API, proven with the edge secret. The address lets the API keep
 * per-network rate limits per listener rather than per web server. Empty when nothing is known.
 */
export function edgeHeaders(viewer: Viewer, cfg: ServerConfig = config()): Record<string, string> {
  if (!viewer.territory && !viewer.clientAddress) return {};
  return {
    ...(viewer.territory ? { [cfg.territoryHeader]: viewer.territory } : {}),
    ...(viewer.clientAddress ? { [CLIENT_ADDRESS_HEADER]: viewer.clientAddress } : {}),
    [EDGE_SECRET_HEADER]: cfg.edgeSecret,
  };
}
