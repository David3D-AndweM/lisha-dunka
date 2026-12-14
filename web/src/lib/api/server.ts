import "server-only";
import createClient from "openapi-fetch";
import { headers } from "next/headers";
import type { paths } from "@/lib/api/schema";
import { config, clientAddressFrom, edgeHeaders, territoryFrom } from "@/lib/config";
import { session } from "@/lib/auth/session";
import { fetchInBatches } from "@/lib/api/batch";
import { likedAmong } from "@/lib/api/likes";
import { log } from "@/lib/log";
import type { components } from "@/lib/api/schema";

/**
 * Typed API client for Server Components and Route Handlers. Forwards the trusted edge territory, and the user's
 * access token while it is valid. Server Components cannot rewrite cookies, so token refresh happens in the
 * request proxy and the BFF route before rendering; an expired token here simply means an anonymous call.
 */
export async function api() {
  const cfg = config();
  const incoming = await headers();
  const s = await session();
  const territory = territoryFrom(incoming);
  const token = s.accessToken && s.expiresAt && s.expiresAt > Date.now() ? s.accessToken : undefined;
  return createClient<paths>({
    baseUrl: `${cfg.apiBaseUrl}`,
    headers: {
      ...edgeHeaders({ territory, clientAddress: clientAddressFrom(incoming, cfg) }, cfg),
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    cache: "no-store",
    // Requests carry the edge secret and a bearer token; never let a redirect carry them to another host.
    redirect: "manual",
  });
}

export type SessionState = "active" | "refreshable" | "anonymous";

/** "refreshable": the access token expired but a refresh token exists; send the user through /auth/refresh. */
export async function sessionState(): Promise<SessionState> {
  const s = await session();
  if (s.accessToken && s.expiresAt && s.expiresAt > Date.now()) return "active";
  return s.refreshToken ? "refreshable" : "anonymous";
}

export async function isSignedIn(): Promise<boolean> {
  return (await sessionState()) !== "anonymous";
}

/** Absolute CDN URL for an artwork derivative (`/artwork/.../{edge}.jpg`, public per the edge policy). */
export function artworkUrl(artworkPath: string | null | undefined, edge: 64 | 300 | 640 | 1000): string | null {
  if (!artworkPath) return null;
  return `${config().cdnBaseUrl}/${artworkPath.replace(/^\/+/, "")}/${edge}.jpg`;
}

type RecordingSummary = components["schemas"]["RecordingSummary"];
type ApiClient = Awaited<ReturnType<typeof api>>;

/** A batch lookup that failed: logged with what support needs, then reported to the caller. */
class LookupFailed extends Error {}

async function lookup<T>(name: string, call: () => Promise<{ data?: T; error?: unknown; response: Response }>): Promise<T> {
  let result: { data?: T; error?: unknown; response: Response };
  try {
    result = await call();
  } catch (cause) { // network failure or timeout: no HTTP response at all
    log("warn", `${name} lookup failed`, { status: null, cause: cause instanceof Error ? cause.message : String(cause) });
    throw new LookupFailed(name);
  }
  const { data, error, response } = result;
  if (error !== undefined || data === undefined) {
    const requestId = (error as { requestId?: unknown } | undefined)?.requestId;
    log("warn", `${name} lookup failed`, { status: response.status, requestId: typeof requestId === "string" ? requestId : null });
    throw new LookupFailed(name);
  }
  return data;
}

export interface Summaries {
  readonly byId: ReadonlyMap<string, RecordingSummary>;
  /** Ids whose details could not be loaded (as opposed to recordings that are no longer published). */
  readonly failed: ReadonlySet<string>;
}

/** Published recordings among `ids` (any number; batched). Unpublished ones are absent; failed ones are listed. */
export async function recordingSummaries(client: ApiClient, ids: readonly string[]): Promise<Summaries> {
  const { results, failed } = await fetchInBatches(
    (batch) => lookup("recording", () => client.GET("/api/v1/recordings", { params: { query: { ids: batch } } })),
    ids,
  );
  return { byId: new Map(results.map((summary) => [summary.id, summary])), failed: new Set(failed) };
}

/** Which of `ids` the signed-in listener has liked; empty for anonymous visitors. A failed batch reads as "not liked". */
export async function likedRecordings(client: ApiClient, ids: readonly string[]): Promise<Set<string>> {
  if (ids.length === 0 || (await sessionState()) !== "active") return new Set();
  return likedAmong((batch) => lookup("liked", () => client.GET("/api/v1/me/likes/lookup", { params: { query: { ids: batch } } })), ids);
}
