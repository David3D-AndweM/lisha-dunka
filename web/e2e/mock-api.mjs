// Zero-dependency stand-in for the Lisha API, OIDC provider and CDN, used by Playwright e2e tests.
// Response shapes follow docs/api/openapi.json. Behaviour mirrors the real API where tests depend on it:
// playback requires a bearer token AND the edge territory header, likes require a bearer token.
import { createServer } from "node:http";
import { createHash, generateKeyPairSync, randomUUID, sign } from "node:crypto";
import { handleStudio } from "./mock-studio.mjs";
import { handleFinance, setFinanceAccess } from "./mock-finance.mjs";
import { EDGE_SECRET } from "./edge.mjs";

const PORT = Number(process.env.MOCK_PORT ?? 4010);
const ORIGIN = `http://localhost:${PORT}`;
const ISSUER = `${ORIGIN}/realms/test`;
const CLIENT_ID = "lisha-web";

const { privateKey, publicKey } = generateKeyPairSync("rsa", { modulusLength: 2048 });
const jwk = { ...publicKey.export({ format: "jwk" }), kid: "test-key", use: "sig", alg: "RS256" };

const ids = {
  artist: "11111111-1111-4111-8111-111111111111",
  release: "22222222-2222-4222-8222-222222222222",
  recording: "33333333-3333-4333-8333-333333333333",
  recording2: "44444444-4444-4444-8444-444444444444",
  playlist: "55555555-5555-4555-8555-555555555555",
  asset: "66666666-6666-4666-8666-666666666666",
};

const release = {
  id: ids.release, artistId: ids.artist, title: "Copper Skies", type: "EP", status: "PUBLISHED", rightsStatus: "APPROVED",
  territories: ["ZM"], availableFrom: null, availableTo: null, artworkStatus: "VALIDATED", artworkPath: `artwork/${ids.release}/${ids.asset}`,
  recordings: [
    { id: ids.recording, trackNumber: 1, title: "Kalindula Morning", isrc: null, durationMs: 214000, mediaStatus: "VALIDATED" },
    { id: ids.recording2, trackNumber: 2, title: "Lusaka Nights", isrc: null, durationMs: 187000, mediaStatus: "VALIDATED" },
  ],
};

const chart = {
  id: randomUUID(), territory: "ZM", periodStart: "2026-12-05", periodEnd: "2026-12-11", generatedAt: new Date().toISOString(),
  methodology: { version: "top20-v1", windowDays: 7, minListenerDays: 2, chartSize: 20, description: "Distinct listener-days of qualified streams over 7 days." },
  entries: [
    { rank: 1, recordingId: ids.recording, score: 1520, title: "Kalindula Morning", subtitle: "Mwila · Copper Skies", artworkPath: release.artworkPath },
    { rank: 2, recordingId: ids.recording2, score: 980, title: "Lusaka Nights", subtitle: "Mwila · Copper Skies", artworkPath: release.artworkPath },
  ],
};

// Per-subject state: every sign-in gets its own subject, so parallel tests never see each other's data.
const state = { codes: new Map(), requests: [], likes: new Map() };
const subjectOf = (auth) => /^Bearer mock-access-([0-9a-f-]{36})\./.exec(auth)?.[1] ?? null;
const likesOf = (sub) => { if (!state.likes.has(sub)) state.likes.set(sub, new Set()); return state.likes.get(sub); };

function base64url(input) {
  return Buffer.from(input).toString("base64url");
}

function idToken(sub, nonce) {
  const now = Math.floor(Date.now() / 1000);
  const header = base64url(JSON.stringify({ alg: "RS256", typ: "JWT", kid: "test-key" }));
  const payload = base64url(JSON.stringify({ iss: ISSUER, aud: CLIENT_ID, sub, iat: now, exp: now + 300, nonce, name: "Test Listener" }));
  const signature = sign("RSA-SHA256", Buffer.from(`${header}.${payload}`), privateKey).toString("base64url");
  return `${header}.${payload}.${signature}`;
}

function send(res, status, body, headers = {}) {
  const isJson = body !== undefined && typeof body !== "string" && !Buffer.isBuffer(body);
  res.writeHead(status, { "content-type": isJson ? "application/json" : "text/plain", ...headers });
  res.end(isJson ? JSON.stringify(body) : body);
}

const apiError = (code, message) => ({ code, message, retryable: false, details: {}, requestId: randomUUID() });

async function readBytes(req) {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  return Buffer.concat(chunks);
}

async function readBody(req) {
  return (await readBytes(req)).toString("utf8");
}

const server = createServer(async (req, res) => {
  const url = new URL(req.url, ORIGIN);
  const path = url.pathname;
  const auth = req.headers.authorization ?? "";
  // Like the real API: a territory counts only when the edge secret proves who sent it.
  const fromEdge = req.headers["x-lisha-edge-secret"] === EDGE_SECRET;
  const territory = fromEdge ? req.headers["x-lisha-viewer-country"] : undefined;
  const clientAddress = fromEdge ? req.headers["x-lisha-client-address"] ?? null : null;
  state.requests.push({
    method: req.method, path, query: url.search, territory: territory ?? null, clientAddress,
    authorized: auth.startsWith("Bearer mock-access-"), subject: subjectOf(auth),
  });

  // --- test introspection ---
  if (path === "/__requests") return send(res, 200, state.requests);
  // Whether the signed-in person holds MANAGE_REFUNDS; also resets the refund queue.
  if (path === "/__finance-access") {
    return setFinanceAccess(url.searchParams.get("subject"), url.searchParams.get("granted") !== "false"), send(res, 200, "");
  }

  // --- OIDC provider ---
  if (path === "/realms/test/.well-known/openid-configuration") {
    return send(res, 200, {
      issuer: ISSUER,
      authorization_endpoint: `${ISSUER}/protocol/openid-connect/auth`,
      token_endpoint: `${ISSUER}/protocol/openid-connect/token`,
      jwks_uri: `${ISSUER}/protocol/openid-connect/certs`,
      end_session_endpoint: `${ISSUER}/protocol/openid-connect/logout`,
      response_types_supported: ["code"],
      subject_types_supported: ["public"],
      id_token_signing_alg_values_supported: ["RS256"],
      code_challenge_methods_supported: ["S256"],
      token_endpoint_auth_methods_supported: ["none", "client_secret_post"],
    });
  }
  if (path === "/realms/test/protocol/openid-connect/certs") return send(res, 200, { keys: [jwk] });
  if (path === "/realms/test/protocol/openid-connect/auth") {
    const p = url.searchParams;
    if (p.get("response_type") !== "code" || p.get("code_challenge_method") !== "S256" || !p.get("code_challenge") || !p.get("state") || p.get("client_id") !== CLIENT_ID) {
      return send(res, 400, "invalid authorization request");
    }
    const code = randomUUID();
    state.codes.set(code, { challenge: p.get("code_challenge"), nonce: p.get("nonce"), redirectUri: p.get("redirect_uri") });
    const target = new URL(p.get("redirect_uri"));
    target.searchParams.set("code", code);
    target.searchParams.set("state", p.get("state"));
    target.searchParams.set("iss", ISSUER);
    return send(res, 302, "", { location: target.toString() });
  }
  if (path === "/realms/test/protocol/openid-connect/token" && req.method === "POST") {
    const form = new URLSearchParams(await readBody(req));
    if (form.get("grant_type") === "authorization_code") {
      const entry = state.codes.get(form.get("code"));
      state.codes.delete(form.get("code"));
      const verifierHash = createHash("sha256").update(form.get("code_verifier") ?? "").digest("base64url");
      if (!entry || verifierHash !== entry.challenge || form.get("redirect_uri") !== entry.redirectUri) return send(res, 400, { error: "invalid_grant" });
      const sub = randomUUID();
      return send(res, 200, {
        access_token: `mock-access-${sub}.${randomUUID()}`, refresh_token: `mock-refresh-${sub}.${randomUUID()}`, token_type: "Bearer", expires_in: 300,
        id_token: idToken(sub, entry.nonce),
      });
    }
    const refreshSub = /^mock-refresh-([0-9a-f-]{36})\./.exec(form.get("refresh_token") ?? "")?.[1];
    if (form.get("grant_type") === "refresh_token" && refreshSub) {
      return send(res, 200, { access_token: `mock-access-${refreshSub}.${randomUUID()}`, refresh_token: `mock-refresh-${refreshSub}.${randomUUID()}`, token_type: "Bearer", expires_in: 300 });
    }
    return send(res, 400, { error: "unsupported_grant_type" });
  }

  // --- Studio (artist portal) and presigned storage ---
  if (await handleStudio({ req, res, url, sub: subjectOf(auth), origin: ORIGIN, send, apiError, readBody, readBytes })) return;

  // --- Finance console ---
  if (await handleFinance({ req, res, url, sub: subjectOf(auth), send, apiError, readBody })) return;

  // --- Lisha API ---
  if (path === "/api/v1/charts/ZM/top") return send(res, 200, chart);
  if (path.startsWith("/api/v1/charts/")) return send(res, 404, apiError("NOT_FOUND", "Chart not found"));
  if (path === "/api/v1/search") {
    const q = (url.searchParams.get("q") ?? "").toLowerCase();
    const hits = q.length === 0 ? [] : [
      { type: "ARTIST", id: ids.artist, releaseId: null, artistId: ids.artist, title: "Mwila", subtitle: null, artworkPath: null },
      { type: "RELEASE", id: ids.release, releaseId: ids.release, artistId: ids.artist, title: "Copper Skies", subtitle: "Mwila", artworkPath: release.artworkPath },
      { type: "RECORDING", id: ids.recording, releaseId: ids.release, artistId: ids.artist, title: "Kalindula Morning", subtitle: "Mwila · Copper Skies", artworkPath: release.artworkPath },
    ].filter((h) => h.title.toLowerCase().includes(q) || (h.subtitle ?? "").toLowerCase().includes(q));
    return send(res, 200, { hits, nextOffset: null });
  }
  if (path === `/api/v1/releases/${ids.release}`) return send(res, 200, release);
  if (path.startsWith("/api/v1/releases/")) return send(res, 404, apiError("NOT_FOUND", "Release not found"));
  if (path === "/api/v1/recordings") {
    // openapi-fetch sends repeated ids=a&ids=b; Spring also accepts a comma list, so the mock takes both.
    const wanted = url.searchParams.getAll("ids").flatMap((value) => value.split(",")).filter(Boolean);
    if (wanted.length > 100) return send(res, 400, apiError("VALIDATION_FAILED", "at most 100 ids per request"));
    const published = release.recordings.filter((r) => r.id !== ids.recording2); // track 2 is withdrawn in this fixture
    const summaries = wanted.map((id) => published.find((r) => r.id === id)).filter(Boolean).map((r) => ({
      id: r.id, title: r.title, durationMs: r.durationMs, releaseId: release.id, releaseTitle: release.title,
      artworkPath: release.artworkPath, artistId: ids.artist, artistName: "Mwila", territories: release.territories,
    }));
    return send(res, 200, summaries);
  }
  if (path === `/api/v1/artists/${ids.artist}`) return send(res, 200, { id: ids.artist, name: "Mwila" });
  if (path === "/api/v1/playlists/66666666-6666-4666-8666-666666666666") return send(res, 503, apiError("DEPENDENCY_UNAVAILABLE", "Try again"));
  if (path === `/api/v1/playlists/${ids.playlist}`) {
    // 102 items, paged like the API: after = last position seen, limit 1..100 (default 100), nextAfter on all but the last page.
    const all = Array.from({ length: 102 }, (_, position) =>
      position === 1 ? { position, recordingId: ids.recording2, available: false } : { position, recordingId: ids.recording, available: true });
    const after = Number(url.searchParams.get("after") ?? -1);
    const limit = Number(url.searchParams.get("limit") ?? 100);
    if (!Number.isInteger(after) || after < -1 || !Number.isInteger(limit) || limit < 1 || limit > 100) return send(res, 400, apiError("VALIDATION_FAILED", "Invalid paging"));
    const rest = all.filter((item) => item.position > after);
    const items = rest.slice(0, limit);
    return send(res, 200, { id: ids.playlist, ownerId: randomUUID(), name: "Zambian Hip-Hop Essentials", visibility: "PUBLIC", version: 3,
      itemCount: all.length, items, ...(rest.length > limit ? { nextAfter: items.at(-1).position } : {}) });
  }

  const authed = auth.startsWith("Bearer mock-access-");
  if (path === "/api/v1/me") return authed ? send(res, 200, { accountId: randomUUID(), displayName: "Test Listener", status: "ACTIVE" }) : send(res, 401, apiError("UNAUTHENTICATED", "Authentication required"));
  if (path === "/api/v1/playback-sessions" && req.method === "POST") {
    if (!authed) return send(res, 401, apiError("UNAUTHENTICATED", "Authentication required"));
    if (territory !== "ZM") return send(res, 403, apiError("NOT_AVAILABLE_IN_TERRITORY", "Region could not be determined"));
    const body = JSON.parse(await readBody(req));
    const grant = `v1.${base64url(`${randomUUID()}|${body.recordingId}|STANDARD|${Math.floor(Date.now() / 1000) + 600}`)}.sig`;
    return send(res, 201, {
      playbackSessionId: randomUUID(), recordingId: body.recordingId, quality: "STANDARD", playbackGrant: grant,
      mediaUrl: `${ORIGIN}/g/${grant}/recordings/${body.recordingId}/${ids.asset}/standard/index.m3u8`,
      expiresAt: new Date(Date.now() + 600_000).toISOString(), integratedLufs: -14.2,
    });
  }
  const like = path.match(/^\/api\/v1\/me\/likes\/([0-9a-f-]{36})$/);
  if (like) {
    if (!authed) return send(res, 401, apiError("UNAUTHENTICATED", "Authentication required"));
    if (req.method === "PUT") likesOf(subjectOf(auth)).add(like[1]);
    if (req.method === "DELETE") likesOf(subjectOf(auth)).delete(like[1]);
    return send(res, 204, "");
  }
  if (path === "/api/v1/me/likes") {
    if (!authed) return send(res, 401, apiError("UNAUTHENTICATED", "Authentication required"));
    const items = [...likesOf(subjectOf(auth))].reverse().map((recordingId) => ({ recordingId, addedAt: new Date().toISOString(), available: true }));
    return send(res, 200, { items, nextCursor: null });
  }
  if (path === "/api/v1/me/likes/lookup") {
    if (!authed) return send(res, 401, apiError("UNAUTHENTICATED", "Authentication required"));
    const ids = url.searchParams.getAll("ids");
    if (ids.length < 1 || ids.length > 100) return send(res, 400, apiError("VALIDATION_FAILED", "ids must contain 1..100 recordings"));
    return send(res, 200, ids.filter((id) => likesOf(subjectOf(auth)).has(id)));
  }
  if (path === "/api/v1/me/playlists") return authed ? send(res, 200, []) : send(res, 401, apiError("UNAUTHENTICATED", "Authentication required"));

  // --- CDN: grant-in-path HLS delivery ---
  if (path.startsWith("/g/") && path.endsWith("index.m3u8")) {
    return send(res, 200, "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-ENDLIST\n", {
      "content-type": "application/vnd.apple.mpegurl", "access-control-allow-origin": "*",
    });
  }
  if (path.startsWith("/artwork/")) {
    // 1x1 transparent PNG
    return send(res, 200, Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=", "base64"), { "content-type": "image/png" });
  }
  return send(res, 404, apiError("NOT_FOUND", `No mock for ${req.method} ${path}`));
});

server.listen(PORT, () => console.log(`mock API listening on ${ORIGIN}`));
export { ids };
