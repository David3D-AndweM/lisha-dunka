// Studio half of the mock API: artists, drafts, tracks, uploads, rights and statements, per signed-in subject.
// Mirrors the real API where tests depend on it: membership scoping (FORBIDDEN for others' artists), submission gates
// with the backend's wording, exact-100% splits, and an upload pipeline that verifies the declared SHA-256 against the
// bytes actually stored, so the browser's streaming hash is checked end to end.
import { createHash, randomUUID } from "node:crypto";

const studio = { artists: new Map(), releases: new Map(), recordings: new Map(), sessions: new Map(), parties: new Map(), snapshots: new Map() };

const PROCESSING_MS = 800;

function gates(release) {
  const recordings = release.recordingIds.map((id) => studio.recordings.get(id));
  const failures = [];
  if (recordings.length === 0) failures.push("release has no recordings");
  if (recordings.some((r) => r.mediaStatus !== "VALIDATED")) failures.push("all recordings must have validated media");
  if (release.territories.length === 0) failures.push("at least one territory is required");
  if (release.artworkStatus !== "VALIDATED") failures.push("validated cover artwork is required");
  if (release.type === "SINGLE" && recordings.length > 3) failures.push("a single may contain at most 3 recordings");
  return failures;
}

/** Applies processing outcomes whose simulated time has passed. */
function settle(now = Date.now()) {
  for (const s of studio.sessions.values()) {
    if (s.state !== "PROCESSING" || now < s.readyAt) continue;
    const verified = s.stored && s.stored.length === s.sizeBytes && createHash("sha256").update(s.stored).digest("hex") === s.sha256;
    s.state = verified ? "VALIDATED" : "REJECTED";
    s.message = verified ? null : "checksum does not match the declared sha256";
    if (s.kind === "audio") {
      const recording = studio.recordings.get(s.targetId);
      recording.mediaStatus = verified ? "VALIDATED" : "FAILED";
      if (verified) recording.durationMs = 201_000;
    } else {
      const release = studio.releases.get(s.targetId);
      release.artworkStatus = verified ? "VALIDATED" : "FAILED";
      if (verified) release.artworkPath = `artwork/${release.id}/${s.id}`;
    }
  }
}

const releaseView = (r) => ({
  id: r.id, artistId: r.artistId, title: r.title, type: r.type, status: r.status, rightsStatus: "PENDING", territories: r.territories,
  availableFrom: null, availableTo: null, artworkStatus: r.artworkStatus, artworkPath: r.artworkPath,
  recordings: r.recordingIds.map((id) => studio.recordings.get(id)).sort((a, b) => a.trackNumber - b.trackNumber)
    .map(({ id, trackNumber, title, isrc, durationMs, mediaStatus }) => ({ id, trackNumber, title, isrc, durationMs, mediaStatus })),
});

const latestOutcome = (kind, targetId) => {
  const mine = [...studio.sessions.values()].filter((s) => s.kind === kind && s.targetId === targetId && s.state !== "AWAITING_UPLOAD");
  const s = mine.at(-1);
  return s ? { state: s.state, message: s.message, uploadedAt: new Date(s.completedAt).toISOString() } : null;
};

/**
 * Handles studio routes; returns false when the request is not a studio route.
 * @param {{ req: import("node:http").IncomingMessage, res: import("node:http").ServerResponse, url: URL, sub: string | null,
 *   origin: string, send: Function, apiError: Function, readBody: Function, readBytes: Function }} ctx
 */
export async function handleStudio({ req, res, url, sub, origin, send, apiError, readBody, readBytes }) {
  const path = url.pathname;
  const method = req.method;
  const forbidden = () => send(res, 403, apiError("FORBIDDEN", "Access denied"));
  const unauthenticated = () => send(res, 401, apiError("UNAUTHENTICATED", "Authentication required"));
  const isMember = (artistId) => studio.artists.get(artistId)?.members.has(sub) ?? false;
  const editableRelease = (id) => { const r = studio.releases.get(id); return r && isMember(r.artistId) ? r : null; };

  // --- storage (presigned PUT target, cross-origin from the web app) ---
  const storage = path.match(/^\/__storage\/([0-9a-f-]{36})$/);
  if (storage) {
    // Like an S3/MinIO CORS rule with AllowedHeaders "*": reflect the requested headers. (Playwright adds the edge
    // territory header to every browser request; real browsers send only content-type.)
    const cors = {
      "access-control-allow-origin": "http://localhost:3000", "access-control-allow-methods": "PUT",
      "access-control-allow-headers": "content-type", // what the real bucket allows (infra/storage/quarantine-bucket-cors.json)
    };
    if (method === "OPTIONS") return send(res, 204, "", cors), true;
    const session = studio.sessions.get(storage[1]);
    if (method !== "PUT" || !session || session.state !== "AWAITING_UPLOAD") return send(res, 403, "", cors), true;
    if (req.headers["content-type"] !== session.contentType) return send(res, 403, "signature mismatch: content-type", cors), true;
    session.stored = await readBytes(req);
    return send(res, 200, "", cors), true;
  }

  const studioRoute = /^\/api\/v1\/(me\/artists|artists$|artists\/[0-9a-f-]{36}\/releases|releases$|releases\/[0-9a-f-]{36}\/(draft|recordings|media-status|artwork-upload-sessions|submit-review|reopen)|recordings\/[0-9a-f-]{36}\/(upload-sessions|rights)|upload-sessions\/|rights-parties|me\/royalty-statements)/;
  if (!studioRoute.test(path)) return false;
  if (!sub) return unauthenticated(), true;
  settle();

  if (path === "/api/v1/me/artists" && method === "GET") {
    const mine = [...studio.artists.values()].filter((a) => a.members.has(sub)).map((a) => ({
      artistId: a.id, name: a.name, roles: ["ARTIST_OWNER"], canEditCatalogue: true, canViewEarnings: true, canManageMembers: true,
    }));
    return send(res, 200, mine), true;
  }
  if (path === "/api/v1/artists" && method === "POST") {
    const { name } = JSON.parse(await readBody(req));
    const id = randomUUID();
    studio.artists.set(id, { id, name, members: new Set([sub]) });
    return send(res, 201, { id }), true;
  }
  const artistReleases = path.match(/^\/api\/v1\/artists\/([0-9a-f-]{36})\/releases$/);
  if (artistReleases && method === "GET") {
    if (!isMember(artistReleases[1])) return forbidden(), true;
    const items = [...studio.releases.values()].filter((r) => r.artistId === artistReleases[1]).reverse().map((r) => ({
      id: r.id, title: r.title, type: r.type, status: r.status, rightsStatus: "PENDING", artworkStatus: r.artworkStatus,
      artworkPath: r.artworkPath, recordingCount: r.recordingIds.length, updatedAt: new Date().toISOString(),
    }));
    return send(res, 200, { items, nextCursor: null }), true;
  }
  if (path === "/api/v1/releases" && method === "POST") {
    const body = JSON.parse(await readBody(req));
    if (!isMember(body.artistId)) return forbidden(), true;
    const id = randomUUID();
    studio.releases.set(id, { id, artistId: body.artistId, title: body.title, type: body.type, territories: body.territories, status: "DRAFT", artworkStatus: "MISSING", artworkPath: null, recordingIds: [], note: null });
    return send(res, 201, { id }), true;
  }

  const releaseRoute = path.match(/^\/api\/v1\/releases\/([0-9a-f-]{36})\/([a-z-]+)$/);
  if (releaseRoute) {
    const release = editableRelease(releaseRoute[1]);
    if (!release) return forbidden(), true;
    const action = releaseRoute[2];
    if (action === "draft" && method === "GET") return send(res, 200, { release: releaseView(release), submissionGateFailures: gates(release), reviewNote: release.note }), true;
    if (action === "media-status" && method === "GET") {
      return send(res, 200, { recordings: release.recordingIds.map((id) => ({ recordingId: id, latest: latestOutcome("audio", id) })), artwork: latestOutcome("artwork", release.id) }), true;
    }
    if (action === "recordings" && method === "POST") {
      const body = JSON.parse(await readBody(req));
      if (release.status !== "DRAFT") return send(res, 409, apiError("CONFLICT", "Recordings can only be added to a draft release")), true;
      if (release.recordingIds.some((id) => studio.recordings.get(id).trackNumber === body.trackNumber)) {
        return send(res, 409, apiError("CONFLICT", "Track number already used")), true;
      }
      const id = randomUUID();
      studio.recordings.set(id, { id, releaseId: release.id, trackNumber: body.trackNumber, title: body.title, isrc: body.isrc ?? null, durationMs: null, mediaStatus: "PENDING" });
      release.recordingIds.push(id);
      return send(res, 201, { id }), true;
    }
    if (action === "artwork-upload-sessions" && method === "POST") { await openSession("artwork", release.id); return true; }
    if (action === "submit-review" && method === "POST") {
      const failures = gates(release);
      if (failures.length > 0) {
        return send(res, 409, { ...apiError("CONFLICT", "Release does not meet the required gates"), details: Object.fromEntries(failures.map((f, i) => [`gate${i}`, f])) }), true;
      }
      if (release.status !== "DRAFT") return send(res, 409, apiError("CONFLICT", `Release cannot move from ${release.status} to IN_REVIEW`)), true;
      release.status = "IN_REVIEW";
      return send(res, 200, releaseView(release)), true;
    }
    if (action === "reopen" && method === "POST") {
      if (release.status !== "REJECTED") return send(res, 409, apiError("CONFLICT", `Release cannot move from ${release.status} to DRAFT`)), true;
      release.status = "DRAFT";
      return send(res, 200, releaseView(release)), true;
    }
  }

  const recordingRoute = path.match(/^\/api\/v1\/recordings\/([0-9a-f-]{36})\/(upload-sessions|rights)$/);
  if (recordingRoute) {
    const recording = studio.recordings.get(recordingRoute[1]);
    if (!recording || !editableRelease(recording.releaseId)) return forbidden(), true;
    if (recordingRoute[2] === "upload-sessions" && method === "POST") { await openSession("audio", recording.id); return true; }
    if (recordingRoute[2] === "rights" && method === "GET") return send(res, 200, (studio.snapshots.get(recording.id) ?? []).slice().reverse()), true;
    if (recordingRoute[2] === "rights" && method === "POST") {
      const body = JSON.parse(await readBody(req));
      const total = body.splits.reduce((s, x) => s + x.basisPoints, 0);
      if (total !== 10_000) return send(res, 400, apiError("VALIDATION_FAILED", "splits must total exactly 10000 basis points")), true;
      const list = studio.snapshots.get(recording.id) ?? [];
      const snapshotId = randomUUID();
      list.push({
        snapshotId, version: list.length + 1, status: "PENDING", territories: body.territories, effectiveFrom: body.effectiveFrom, effectiveTo: null,
        evidenceRef: body.evidenceRef, reviewReason: null,
        splits: body.splits.map((s) => ({ partyId: s.partyId, displayName: studio.parties.get(s.partyId)?.displayName ?? "?", basisPoints: s.basisPoints })),
      });
      studio.snapshots.set(recording.id, list);
      return send(res, 201, { id: snapshotId }), true;
    }
  }

  const complete = path.match(/^\/api\/v1\/upload-sessions\/([0-9a-f-]{36})\/complete$/);
  if (complete && method === "POST") {
    const session = studio.sessions.get(complete[1]);
    if (!session || session.owner !== sub) return forbidden(), true;
    if (!session.stored) return send(res, 409, apiError("CONFLICT", "No uploaded object found for this session")), true;
    if (session.state === "AWAITING_UPLOAD") {
      session.state = "PROCESSING";
      session.completedAt = Date.now();
      session.readyAt = Date.now() + PROCESSING_MS;
    }
    return send(res, 202, { uploadSessionId: session.id, assetId: session.id, status: "PROCESSING" }), true;
  }

  if (path === "/api/v1/rights-parties") {
    if (method === "GET") {
      const mine = [...studio.parties.values()].filter((p) => p.createdBy === sub).map((p) => ({ id: p.id, displayName: p.displayName, linkedToMe: p.linkedTo === sub }));
      return send(res, 200, mine), true;
    }
    if (method === "POST") {
      const body = JSON.parse(await readBody(req));
      const id = randomUUID();
      studio.parties.set(id, { id, displayName: body.displayName, createdBy: sub, linkedTo: body.linkToMe ? sub : null });
      return send(res, 201, { id }), true;
    }
  }

  if (path === "/api/v1/me/royalty-statements" && method === "GET") {
    // A finalized line for any payee linked to the caller, on the public fixture recording (so titles resolve).
    const linked = [...studio.parties.values()].filter((p) => p.linkedTo === sub);
    const lines = linked.map((p) => ({
      runId: "77777777-7777-4777-8777-777777777777", poolId: "ZM-2026-11", periodStart: "2026-11-01", periodEnd: "2026-11-30", currency: "ZMW",
      partyId: p.id, recordingId: "33333333-3333-4333-8333-333333333333", rightsVersion: "1", amountMinor: 123_457, policyVersion: "streamshare-v1",
    }));
    return send(res, 200, { lines }), true;
  }

  return send(res, 404, apiError("NOT_FOUND", `No studio mock for ${method} ${path}`)), true;

  async function openSession(kind, targetId) {
    {
      const body = JSON.parse(await readBody(req));
      if (!/^[0-9a-f]{64}$/.test(body.sha256) || !(body.sizeBytes > 0)) return send(res, 400, apiError("VALIDATION_FAILED", "Invalid upload request"));
      const id = randomUUID();
      studio.sessions.set(id, { id, kind, targetId, owner: sub, contentType: body.contentType, sizeBytes: body.sizeBytes, sha256: body.sha256, state: "AWAITING_UPLOAD", stored: null, message: null });
      return send(res, 201, {
        uploadSessionId: id, method: "PUT", uploadUrl: `${origin}/__storage/${id}`,
        requiredHeaders: { "Content-Type": body.contentType }, expiresAt: new Date(Date.now() + 900_000).toISOString(),
      });
    }
  }
}

export { studio };
