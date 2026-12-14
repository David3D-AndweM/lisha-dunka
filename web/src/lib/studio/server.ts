import "server-only";
import { redirect } from "next/navigation";
import { api, sessionState } from "@/lib/api/server";
import { session } from "@/lib/auth/session";
import { ensureFreshSession } from "@/lib/auth/tokens";

/** Studio pages require a signed-in artist; an expired token goes through refresh and comes back. */
export async function requireStudioSession(returnTo: string): Promise<void> {
  const state = await sessionState();
  const target = encodeURIComponent(returnTo);
  if (state === "anonymous") redirect(`/auth/login?returnTo=${target}`);
  if (state === "refreshable") redirect(`/auth/refresh?returnTo=${target}`);
}

export type StudioClient = Awaited<ReturnType<typeof api>>;

/**
 * API client for Server Actions. Actions may write cookies, so the access token is refreshed here when close to
 * expiry; a session that cannot be refreshed yields null and the action reports "signed out" instead of failing
 * with a dead token.
 */
export async function actionClient(): Promise<StudioClient | null> {
  const outcome = await ensureFreshSession(await session());
  if (outcome === "anonymous" || outcome === "ended") return null;
  return api();
}
