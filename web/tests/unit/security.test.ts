import { describe, expect, it } from "vitest";
import { isAllowed } from "@/lib/bff/allowlist";
import { isSameOriginRequest } from "@/lib/bff/csrf";
import { buildCsp } from "@/lib/csp";
import { clientAddressFrom, edgeHeaders, parseConfig, territoryFrom } from "@/lib/config";

const id = "123e4567-e89b-12d3-a456-426614174000";

describe("BFF allow-list", () => {
  it("permits listener operations", () => {
    expect(isAllowed("POST", "playback-sessions")).toBe(true);
    expect(isAllowed("PUT", `me/likes/${id}`)).toBe(true);
    expect(isAllowed("DELETE", `playlists/${id}/items/3`)).toBe(true);
  });

  it("refuses privileged, unknown and traversal paths", () => {
    for (const path of ["royalty-runs", `payouts/${id}/approve`, `releases/${id}/publish`, "settlement-reports", "webhooks/sandbox",
      `me/likes/${id}/../../royalty-runs`, `/me/likes/${id}`, "me//likes", "me/likes/not-a-uuid"]) {
      expect(isAllowed("POST", path)).toBe(false);
    }
    expect(isAllowed("GET", "playback-sessions")).toBe(false);
  });
});

describe("CSRF origin check", () => {
  const app = "https://app.example";
  it("accepts same-origin mutations and all safe methods", () => {
    expect(isSameOriginRequest("POST", new Headers({ origin: app }), app)).toBe(true);
    expect(isSameOriginRequest("POST", new Headers({ referer: `${app}/releases/x` }), app)).toBe(true);
    expect(isSameOriginRequest("GET", new Headers(), app)).toBe(true);
  });
  it("rejects cross-site and anonymous-origin mutations", () => {
    expect(isSameOriginRequest("POST", new Headers({ origin: "https://evil.example" }), app)).toBe(false);
    expect(isSameOriginRequest("DELETE", new Headers(), app)).toBe(false);
    expect(isSameOriginRequest("PUT", new Headers({ referer: "not a url" }), app)).toBe(false);
  });
});

describe("Content-Security-Policy", () => {
  it("uses a nonce, never unsafe-inline scripts, and limits media to the CDN", () => {
    const csp = buildCsp({ nonce: "abc123", cdnOrigin: "https://cdn.example", uploadOrigin: "https://uploads.example", isDev: false });
    expect(csp).toContain("script-src 'self' 'nonce-abc123' 'strict-dynamic'");
    expect(csp).not.toMatch(/script-src[^;]*unsafe-inline/);
    expect(csp).not.toContain("unsafe-eval");
    expect(csp).toContain("media-src 'self' blob: https://cdn.example");
    expect(csp).toContain("frame-ancestors 'none'");
    expect(csp).toContain("style-src 'self' 'nonce-abc123'");
    expect(csp).not.toContain("unsafe-inline");
    expect(csp).toContain("upgrade-insecure-requests");
    expect(csp).toContain("connect-src 'self' https://cdn.example https://uploads.example");
  });

  it("does not repeat an origin that serves both media and uploads", () => {
    const csp = buildCsp({ nonce: "n", cdnOrigin: "https://media.example", uploadOrigin: "https://media.example", isDev: false });
    expect(csp).toContain("connect-src 'self' https://media.example;");
  });

  it("adds unsafe-eval only in development and skips the HTTPS upgrade on plain-HTTP local runs", () => {
    const origins = { cdnOrigin: "https://cdn.example", uploadOrigin: "https://uploads.example" };
    expect(buildCsp({ nonce: "n", ...origins, isDev: true })).toContain("'unsafe-eval'");
    expect(buildCsp({ nonce: "n", ...origins, isDev: false, secure: false })).not.toContain("upgrade-insecure-requests");
  });
});

describe("server configuration", () => {
  const base = {
    NODE_ENV: "production",
    LISHA_API_BASE_URL: "https://api.example/",
    LISHA_WEB_BASE_URL: "https://app.example",
    LISHA_OIDC_ISSUER: "https://id.example/realms/lisha",
    LISHA_OIDC_CLIENT_ID: "lisha-web",
    LISHA_WEB_SESSION_SECRET: "x".repeat(32),
    LISHA_CDN_BASE_URL: "https://cdn.example/media",
    LISHA_UPLOAD_ORIGIN: "https://uploads.example/ignored-path",
    LISHA_WEB_DEV_TERRITORY: "ZM",
    LISHA_EDGE_SECRET: "edge-secret-for-unit-tests-0123456789",
  } as NodeJS.ProcessEnv;
  const fromEdge = (country: string, secret = base.LISHA_EDGE_SECRET as string) =>
    new Headers({ "x-lisha-viewer-country": country, "x-lisha-edge-secret": secret });

  it("parses and normalises a valid environment", () => {
    const cfg = parseConfig(base);
    expect(cfg.apiBaseUrl).toBe("https://api.example");
    expect(cfg.cdnOrigin).toBe("https://cdn.example");
    expect(cfg.uploadOrigin).toBe("https://uploads.example");
    expect(cfg.devTerritory).toBeNull(); // never trusted in production
  });

  it("only allows insecure local mode on localhost", () => {
    expect(() => parseConfig({ ...base, LISHA_WEB_INSECURE_LOCAL_MODE: "true" })).toThrow(/only permitted/);
    const local = parseConfig({ ...base, LISHA_WEB_INSECURE_LOCAL_MODE: "true", LISHA_WEB_BASE_URL: "http://localhost:3000" });
    expect(local.isProduction).toBe(false);
    expect(local.devTerritory).toBe("ZM");
  });

  it("fails fast on weak or missing secrets and malformed URLs", () => {
    expect(() => parseConfig({ ...base, LISHA_WEB_SESSION_SECRET: "short" })).toThrow(/at least 32/);
    expect(() => parseConfig({ ...base, LISHA_OIDC_ISSUER: undefined })).toThrow(/LISHA_OIDC_ISSUER/);
    expect(() => parseConfig({ ...base, LISHA_API_BASE_URL: "not a url" })).toThrow();
  });

  it("reads the territory only when the edge proves it with the shared secret, with a development fallback", () => {
    const dev = parseConfig({ ...base, NODE_ENV: "development" });
    expect(territoryFrom(fromEdge("na"), dev)).toBe("NA");
    // A malformed header value is ignored, falling back to the configured development territory.
    expect(territoryFrom(fromEdge("XX; drop"), dev)).toBe("ZM");
    expect(territoryFrom(new Headers(), parseConfig(base))).toBeNull();
  });

  it("ignores a territory a client sent without the edge secret (TDS: client territory is untrusted)", () => {
    const prod = parseConfig(base);
    expect(territoryFrom(fromEdge("ZM"), prod)).toBe("ZM");
    expect(territoryFrom(new Headers({ "x-lisha-viewer-country": "NA" }), prod)).toBeNull();
    expect(territoryFrom(fromEdge("NA", "edge-secret-for-unit-tests-012345678X"), prod)).toBeNull();
    expect(territoryFrom(fromEdge("NA", "short"), prod)).toBeNull();
    expect(territoryFrom(fromEdge("NA", `${base.LISHA_EDGE_SECRET as string}x`), prod)).toBeNull();
  });

  it("requires a strong edge secret and sends it with the territory to the API", () => {
    expect(() => parseConfig({ ...base, LISHA_EDGE_SECRET: undefined })).toThrow(/LISHA_EDGE_SECRET/);
    expect(() => parseConfig({ ...base, LISHA_EDGE_SECRET: "short" })).toThrow(/at least 32/);
    const cfg = parseConfig(base);
    expect(edgeHeaders({ territory: "ZM", clientAddress: null }, cfg)).toEqual({ "X-Lisha-Viewer-Country": "ZM", "X-Lisha-Edge-Secret": base.LISHA_EDGE_SECRET });
    expect(edgeHeaders({ territory: null, clientAddress: null }, cfg)).toEqual({});
  });

  it("passes on the listener's address so API network limits are per listener, not per web server", () => {
    const cfg = parseConfig(base);
    expect(edgeHeaders({ territory: "ZM", clientAddress: "192.0.2.7" }, cfg)).toEqual({
      "X-Lisha-Viewer-Country": "ZM", "X-Lisha-Client-Address": "192.0.2.7", "X-Lisha-Edge-Secret": base.LISHA_EDGE_SECRET,
    });
    expect(edgeHeaders({ territory: null, clientAddress: "2001:db8::1" }, cfg)).toEqual({
      "X-Lisha-Client-Address": "2001:db8::1", "X-Lisha-Edge-Secret": base.LISHA_EDGE_SECRET,
    });
  });

  it("trusts an inbound client address only from the edge and only as an IP literal", () => {
    const cfg = parseConfig(base);
    const inbound = (address: string, secret: string | null = base.LISHA_EDGE_SECRET as string) =>
      new Headers({ "x-lisha-client-address": address, ...(secret ? { "x-lisha-edge-secret": secret } : {}) });
    expect(clientAddressFrom(inbound("192.0.2.7"), cfg)).toBe("192.0.2.7");
    expect(clientAddressFrom(inbound(" 2001:db8::1 "), cfg)).toBe("2001:db8::1");
    expect(clientAddressFrom(inbound("192.0.2.7", null), cfg)).toBeNull();
    expect(clientAddressFrom(inbound("192.0.2.7", "wrong-secret-wrong-secret-wrong-secret"), cfg)).toBeNull();
    for (const bad of ["192.0.2.7, 10.0.0.1", "example.com", "999.1.1.1", "", "fe80::1%eth0"]) expect(clientAddressFrom(inbound(bad), cfg)).toBeNull();
  });

  it("accepts the previous edge secret during a rotation but only ever sends the current one", () => {
    const previous = "previous-edge-secret-for-unit-tests-01";
    const cfg = parseConfig({ ...base, LISHA_EDGE_SECRET_PREVIOUS: previous });
    expect(territoryFrom(fromEdge("NA", previous), cfg)).toBe("NA");
    expect(territoryFrom(fromEdge("NA"), cfg)).toBe("NA");
    expect(clientAddressFrom(new Headers({ "x-lisha-client-address": "192.0.2.7", "x-lisha-edge-secret": previous }), cfg)).toBe("192.0.2.7");
    expect(territoryFrom(fromEdge("NA", `${previous}x`), cfg)).toBeNull();
    expect(edgeHeaders({ territory: "ZM", clientAddress: null }, cfg)["X-Lisha-Edge-Secret"]).toBe(base.LISHA_EDGE_SECRET);
    // Without the variable the previous secret is refused; blank counts as unset.
    expect(territoryFrom(fromEdge("NA", previous), parseConfig(base))).toBeNull();
    expect(territoryFrom(fromEdge("NA", previous), parseConfig({ ...base, LISHA_EDGE_SECRET_PREVIOUS: "  " }))).toBeNull();
  });

  it("refuses a weak previous edge secret or one equal to the current", () => {
    expect(() => parseConfig({ ...base, LISHA_EDGE_SECRET_PREVIOUS: "short" })).toThrow(/LISHA_EDGE_SECRET_PREVIOUS must be at least 32/);
    expect(() => parseConfig({ ...base, LISHA_EDGE_SECRET_PREVIOUS: base.LISHA_EDGE_SECRET })).toThrow(/must differ/);
  });

  it("requires edge secrets to be printable ASCII without inner whitespace, as the API does", () => {
    for (const bad of ["edge secret with spaces 0123456789ab", "edge-secret-ünïcödé-0123456789abcdef"]) {
      expect(() => parseConfig({ ...base, LISHA_EDGE_SECRET: bad })).toThrow(/printable ASCII/);
      expect(() => parseConfig({ ...base, LISHA_EDGE_SECRET_PREVIOUS: bad })).toThrow(/printable ASCII/);
    }
  });
});
