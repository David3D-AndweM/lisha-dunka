import { NextResponse, type NextRequest } from "next/server";
import { responseHeadersFrom } from "@/lib/bff/response-headers";
import { session } from "@/lib/auth/session";
import { ensureFreshSession } from "@/lib/auth/tokens";
import { isAllowed } from "@/lib/bff/allowlist";
import { isSameOriginRequest } from "@/lib/bff/csrf";
import { config, clientAddressFrom, edgeHeaders, territoryFrom } from "@/lib/config";

const MAX_BODY_BYTES = 64 * 1024;
const IDEMPOTENCY_KEY = /^[A-Za-z0-9._:-]{8,128}$/;

function error(status: number, code: string, message: string) {
  return NextResponse.json({ code, message, retryable: false, details: {}, requestId: crypto.randomUUID() }, { status, headers: { "Cache-Control": "no-store" } });
}

/**
 * Backend-for-frontend proxy: the browser never holds an access token. Only allow-listed listener operations are
 * forwarded, mutations must be same-origin, and the trusted territory and idempotency key are passed through.
 */
async function handle(request: NextRequest, { params }: { params: Promise<{ path: string[] }> }) {
  const cfg = config();
  const path = (await params).path.join("/");
  if (!isSameOriginRequest(request.method, request.headers, new URL(cfg.appBaseUrl).origin)) return error(403, "FORBIDDEN", "Cross-site request refused");
  if (!isAllowed(request.method, path)) return error(404, "NOT_FOUND", "Not found");

  const s = await session();
  if ((await ensureFreshSession(s)) === "anonymous" || !s.accessToken) return error(401, "UNAUTHENTICATED", "Sign in to continue");

  const body = ["GET", "DELETE"].includes(request.method) ? undefined : await request.arrayBuffer();
  if (body && body.byteLength > MAX_BODY_BYTES) return error(413, "VALIDATION_FAILED", "Request too large");
  const idempotencyKey = request.headers.get("idempotency-key");
  if (idempotencyKey !== null && !IDEMPOTENCY_KEY.test(idempotencyKey)) return error(400, "VALIDATION_FAILED", "Invalid Idempotency-Key");

  const territory = territoryFrom(request.headers);
  const upstream = await fetch(`${cfg.apiBaseUrl}/api/v1/${path}${request.nextUrl.search}`, {
    method: request.method,
    headers: {
      Authorization: `Bearer ${s.accessToken}`,
      Accept: "application/json",
      ...(body ? { "Content-Type": "application/json" } : {}),
      ...(idempotencyKey ? { "Idempotency-Key": idempotencyKey } : {}),
      ...edgeHeaders({ territory, clientAddress: clientAddressFrom(request.headers, cfg) }, cfg),
    },
    body,
    cache: "no-store",
    redirect: "manual", // the request carries the edge secret and a bearer token: never follow it elsewhere
    signal: AbortSignal.timeout(15_000),
  }).catch(() => null);
  if (!upstream) return error(503, "DEPENDENCY_UNAVAILABLE", "Service temporarily unavailable");

  const responseBody = upstream.status === 204 ? null : await upstream.arrayBuffer();
  return new NextResponse(responseBody, {
    status: upstream.status,
    headers: responseHeadersFrom(upstream.headers),
  });
}

export { handle as GET, handle as POST, handle as PUT, handle as PATCH, handle as DELETE };
