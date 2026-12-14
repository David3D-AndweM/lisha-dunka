import { NextResponse, type NextRequest } from "next/server";
import { session } from "@/lib/auth/session";
import { isSameOriginRequest } from "@/lib/bff/csrf";
import { config } from "@/lib/config";

/** POST only (with an Origin check), so a third-party page cannot sign users out. */
export async function POST(request: NextRequest) {
  const cfg = config();
  if (!isSameOriginRequest("POST", request.headers, new URL(cfg.appBaseUrl).origin)) {
    return NextResponse.json({ code: "FORBIDDEN", message: "Cross-site request refused" }, { status: 403 });
  }
  (await session()).destroy();
  return NextResponse.redirect(new URL("/", cfg.appBaseUrl), { status: 303 });
}
