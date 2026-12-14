import { NextResponse, type NextRequest } from "next/server";
import { buildCsp } from "@/lib/csp";

/**
 * Sets a fresh CSP nonce per request (Next.js reads it from the request header and applies it to framework
 * scripts and styles). Deliberately does nothing else: per the Next.js guidance, Proxy is not the place for network
 * calls or session management, so token refresh lives in route handlers.
 */
export function proxy(request: NextRequest) {
  const nonce = Buffer.from(crypto.randomUUID()).toString("base64");
  const isDev = process.env.NODE_ENV === "development";
  const secure = request.nextUrl.protocol === "https:";
  const policy = buildCsp({
    nonce,
    cdnOrigin: originFromEnv("LISHA_CDN_BASE_URL"),
    uploadOrigin: originFromEnv("LISHA_UPLOAD_ORIGIN"),
    isDev,
    secure,
  });

  const requestHeaders = new Headers(request.headers);
  requestHeaders.set("x-nonce", nonce);
  requestHeaders.set("Content-Security-Policy", policy);
  const response = NextResponse.next({ request: { headers: requestHeaders } });
  response.headers.set("Content-Security-Policy", policy);
  return response;
}

function originFromEnv(name: string): string {
  const value = process.env[name];
  if (!value) throw new Error(`Missing required environment variable ${name}`);
  return new URL(value).origin;
}

export const config = {
  matcher: [
    {
      // Pages only: skip static assets, JSON endpoints (BFF, auth redirects) and link prefetches.
      source: "/((?!bff|auth|_next/static|_next/image|favicon.ico).*)",
      missing: [
        { type: "header", key: "next-router-prefetch" },
        { type: "header", key: "purpose", value: "prefetch" },
      ],
    },
  ],
};
