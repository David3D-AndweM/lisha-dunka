import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Page } from "@playwright/test";
import { EDGE_SECRET } from "./edge.mjs";

const MOCK = "http://localhost:4010";
const RELEASE = "22222222-2222-4222-8222-222222222222";
const PLAYLIST = "55555555-5555-4555-8555-555555555555";

interface Recorded {
  method: string;
  path: string;
  territory: string | null;
  clientAddress: string | null;
  authorized: boolean;
  subject: string | null;
}

async function mockRequests(page: Page): Promise<Recorded[]> {
  return (await (await page.request.get(`${MOCK}/__requests`)).json()) as Recorded[];
}

async function expectAccessible(page: Page) {
  const results = await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"]).analyze();
  // Report the offending elements, not just counts, so a failure is actionable from the CI log alone.
  expect(results.violations.map((v) => `${v.id}: ${v.nodes.map((n) => `${n.target.join(" ")} (${n.failureSummary?.split("\n")[1]?.trim() ?? ""})`).join("; ")}`)).toEqual([]);
}

async function signIn(page: Page, returnTo = "/") {
  await page.goto(`/auth/login?returnTo=${encodeURIComponent(returnTo)}`);
  await page.waitForURL((url) => url.pathname === returnTo);
}

test("home shows the territory chart with its published methodology", async ({ page }) => {
  await page.goto("/");
  await expect(page.getByRole("heading", { level: 1 })).toContainText("Zambia");
  const rows = page.locator(".chart__row");
  await expect(rows).toHaveCount(2);
  await expect(rows.first()).toContainText("Kalindula Morning");
  await expect(page.getByText(/Methodology top20-v1/)).toBeVisible();
  await expectAccessible(page);
});

test("security headers and a nonce-based CSP are sent", async ({ page }) => {
  const response = await page.goto("/");
  const headers = response?.headers() ?? {};
  expect(headers["content-security-policy"]).toMatch(/script-src 'self' 'nonce-[A-Za-z0-9+/=]+' 'strict-dynamic'/);
  expect(headers["content-security-policy"]).not.toMatch(/script-src[^;]*unsafe-inline/);
  expect(headers["x-content-type-options"]).toBe("nosniff");
  expect(headers["referrer-policy"]).toBe("strict-origin-when-cross-origin");
});

test("search keeps the query in the URL and groups results", async ({ page }) => {
  await page.goto("/");
  await page.getByRole("searchbox", { name: /search artists/i }).fill("copper");
  await page.keyboard.press("Enter");
  await expect(page).toHaveURL(/\/search\?q=copper/);
  await expect(page.getByRole("heading", { name: "Releases" })).toBeVisible();
  await expect(page.getByRole("link", { name: "Copper Skies" })).toBeVisible();
  await page.goto("/search?q=zzzz-no-match");
  await expect(page.getByText(/Nothing matched/)).toBeVisible();
  await expectAccessible(page);
});

test("an anonymous listener is asked to sign in instead of failing silently", async ({ page }) => {
  await page.goto(`/releases/${RELEASE}`);
  await page.getByRole("button", { name: "Play Kalindula Morning" }).first().click();
  await expect(page.getByRole("link", { name: "Sign in to listen" })).toBeVisible();
});

test("signing in uses PKCE, and playback fetches a grant then loads the stream from the CDN path", async ({ page }) => {
  // Play the edge in front of the web origin: it proves itself and asserts the listener's country and address.
  const listenerAddress = `2001:db8:${Math.floor(Math.random() * 0xffff).toString(16)}::${Math.floor(Math.random() * 0xffff).toString(16)}`;
  await page.route("http://localhost:3000/**", (route) =>
    route.continue({ headers: { ...route.request().headers(), "x-lisha-edge-secret": EDGE_SECRET, "x-lisha-viewer-country": "ZM", "x-lisha-client-address": listenerAddress } }));
  await signIn(page, `/releases/${RELEASE}`);
  await expect(page.getByRole("button", { name: "Sign out" })).toBeVisible();

  const cookies = await page.context().cookies();
  const sessionCookie = cookies.find((c) => c.name === "lisha_session");
  expect(sessionCookie?.httpOnly).toBe(true);
  expect(sessionCookie?.sameSite).toBe("Lax");
  expect(sessionCookie?.value).not.toContain("mock-access"); // tokens are encrypted, never readable

  const manifest = page.waitForRequest((r) => r.url().startsWith(`${MOCK}/g/`) && r.url().endsWith("/standard/index.m3u8"));
  await page.getByRole("button", { name: "Play Kalindula Morning" }).first().click();
  await manifest;

  // Other tests run in parallel against the same mock; this test's requests carry its own listener address, which
  // also proves the BFF passes the address on (so the API limits this listener, not the whole web server).
  const playback = (await mockRequests(page)).filter((r) =>
    r.method === "POST" && r.path === "/api/v1/playback-sessions" && r.authorized && r.clientAddress === listenerAddress);
  expect(playback).toHaveLength(1);
  expect(playback[0]?.territory).toBe("ZM"); // forwarded from the trusted edge, never from the browser
  await expect(page.getByRole("region", { name: "Now playing" })).toContainText("Kalindula Morning");
});

test("liking a song stores it through the BFF and shows it in the library", async ({ page }) => {
  await signIn(page, `/releases/${RELEASE}`);
  const heart = page.getByRole("button", { name: "Like Kalindula Morning" });
  await expect(heart).toHaveAttribute("aria-pressed", "false");
  await heart.click();
  await expect(heart).toHaveAttribute("aria-pressed", "true");
  await page.reload(); // liked state comes from the server, not just the click
  await expect(page.getByRole("button", { name: "Like Kalindula Morning" })).toHaveAttribute("aria-pressed", "true");
  await page.goto("/library");
  await expect(page.getByText("Kalindula Morning")).toBeVisible();
  await expect(page.getByRole("button", { name: "Like Kalindula Morning" })).toHaveAttribute("aria-pressed", "true");
  await expectAccessible(page);
});

test("the library requires sign-in", async ({ page }) => {
  await page.goto("/library");
  await page.waitForURL((url) => url.pathname === "/library"); // redirected through login and back
  await expect(page.getByRole("heading", { name: "Songs you love" })).toBeVisible();
});

test("a public playlist marks withdrawn tracks as unavailable", async ({ page }) => {
  await page.goto(`/playlists/${PLAYLIST}`);
  await expect(page.getByRole("heading", { name: "Zambian Hip-Hop Essentials" })).toBeVisible();
  await expect(page.getByText("No longer available")).toBeVisible();
  await expect(page.getByRole("button", { name: "Play Kalindula Morning" }).first()).toBeVisible();
  await expectAccessible(page);
});

test("a playlist outage says so instead of claiming the playlist doesn't exist", async ({ page }) => {
  const response = await page.goto("/playlists/66666666-6666-4666-8666-666666666666");
  expect(response?.status()).toBe(200);
  await expect(page.getByText("We couldn't load this playlist. Refresh to try again.")).toBeVisible();
});

test("a long playlist is read a page at a time", async ({ page }) => {
  await page.goto(`/playlists/${PLAYLIST}`);
  await expect(page.getByText("Public playlist · 102 songs")).toBeVisible();
  await expect(page.getByRole("list", { name: "Tracks" }).getByRole("listitem")).toHaveCount(100);
  await page.getByRole("link", { name: "More songs" }).click();
  await expect(page).toHaveURL(new RegExp(`/playlists/${PLAYLIST}\\?after=99$`));
  await expect(page.getByRole("list", { name: "Tracks" }).getByRole("listitem")).toHaveCount(2);
  await expect(page.getByRole("link", { name: "More songs" })).toHaveCount(0);
  await page.getByRole("link", { name: "Back to the start" }).click();
  await expect(page.getByRole("list", { name: "Tracks" }).getByRole("listitem")).toHaveCount(100);
});

test("the BFF refuses cross-site mutations and non-listener operations", async ({ page, request }) => {
  await signIn(page);
  const cookieHeader = (await page.context().cookies()).map((c) => `${c.name}=${c.value}`).join("; ");

  const crossSite = await request.post("/bff/playback-sessions", {
    headers: { Origin: "https://evil.example", Cookie: cookieHeader, "Content-Type": "application/json" },
    data: { recordingId: "33333333-3333-4333-8333-333333333333" },
  });
  expect(crossSite.status()).toBe(403);

  const privileged = await request.post("/bff/royalty-runs", { headers: { Origin: "http://localhost:3000", Cookie: cookieHeader }, data: {} });
  expect(privileged.status()).toBe(404);
});

test("unknown releases render the not-found page", async ({ page }) => {
  const response = await page.goto("/releases/99999999-9999-4999-8999-999999999999");
  expect(response?.status()).toBe(404);
  await expect(page.getByRole("heading", { name: "Nothing playing here" })).toBeVisible();
});

test("the page is keyboard navigable from the skip link", async ({ page, browserName }) => {
  await page.goto("/");
  // Safari's convention: Tab moves between form controls, Option+Tab also reaches links. Test what users press.
  await page.keyboard.press(browserName === "webkit" ? "Alt+Tab" : "Tab");
  await expect(page.getByRole("link", { name: "Skip to content" })).toBeFocused();
  await page.keyboard.press("Enter");
  await expect(page.locator("main")).toBeFocused();
});
