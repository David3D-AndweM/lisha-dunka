import { NextResponse, type NextRequest } from "next/server";
import { safeReturnTo, session } from "@/lib/auth/session";
import { ensureFreshSession } from "@/lib/auth/tokens";
import { config } from "@/lib/config";

/**
 * Refreshes an expired access token (route handlers may write cookies; Server Components may not), then returns
 * to the page. If the refresh token is gone or rejected, starts a new sign-in instead.
 */
export async function GET(request: NextRequest) {
  const cfg = config();
  const returnTo = safeReturnTo(request.nextUrl.searchParams.get("returnTo"));
  const outcome = await ensureFreshSession(await session());
  const target = outcome === "fresh" || outcome === "refreshed" ? returnTo : `/auth/login?returnTo=${encodeURIComponent(returnTo)}`;
  return NextResponse.redirect(new URL(target, cfg.appBaseUrl), { headers: { "Cache-Control": "no-store" } });
}
