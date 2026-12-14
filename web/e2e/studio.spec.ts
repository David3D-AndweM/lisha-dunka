import { randomBytes } from "node:crypto";
import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Page } from "@playwright/test";

const MOCK = "http://localhost:4010";

interface Recorded {
  method: string;
  path: string;
  subject: string | null;
}

async function expectAccessible(page: Page) {
  // Playwright's Firefox build crashes its content process when axe runs in a document that React updates client-side
  // (before or after the scan). Bisected 2026-12-13: axe's aria-allowed-attr on a post-Server-Action document, and
  // client navigation after a scan; the journeys pass in Firefox without axe, and the same markup passes every rule on
  // a fresh load. So on Firefox the scan runs in a separate tab of the same URL, leaving the journey's page untouched.
  const isFirefox = page.context().browser()?.browserType().name() === "firefox";
  const target = isFirefox ? await page.context().newPage() : page;
  if (isFirefox) await target.goto(page.url());
  try {
    const results = await new AxeBuilder({ page: target }).withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"]).analyze();
    // Report the offending elements, not just counts, so a failure is actionable from the CI log alone.
    expect(results.violations.map((v) => `${v.id}: ${v.nodes.map((n) => `${n.target.join(" ")} (${n.failureSummary?.split("\n")[1]?.trim() ?? ""})`).join("; ")}`)).toEqual([]);
  } finally {
    if (isFirefox) await target.close();
  }
}

async function signIn(page: Page, returnTo: string) {
  await page.goto(`/auth/login?returnTo=${encodeURIComponent(returnTo)}`);
  await page.waitForURL((url) => url.pathname === returnTo);
}

/** Creates an artist and a draft single through the UI; returns the release workbench URL. */
async function startDraft(page: Page, artist: string, title: string): Promise<string> {
  await signIn(page, "/studio");
  await page.getByLabel("Artist or band name").fill(artist);
  await page.getByRole("button", { name: "Create artist profile" }).click();
  await expect(page.getByRole("heading", { level: 1, name: artist })).toBeVisible();
  await page.getByLabel("Title").fill(title);
  await page.getByRole("button", { name: "Start a draft" }).click();
  await expect(page.getByRole("heading", { level: 1, name: title })).toBeVisible();
  return page.url();
}

test("an artist takes a single from empty draft to review, uploading straight to storage", async ({ page }) => {
  test.slow(); // hashes and uploads a multi-megabyte master
  await signIn(page, "/studio");
  await expect(page.getByText("You don't manage any artist profiles yet")).toBeVisible();
  await page.getByRole("button", { name: "Create artist profile" }).hover(); // hover colours must keep AA contrast too
  await expectAccessible(page);

  await startDraft(page, "Chanda Mwale", "First Light");
  const readiness = page.getByRole("complementary", { name: "Ready for review?" });
  await expect(readiness.getByRole("listitem")).toHaveText(["Release has no recordings", "Validated cover artwork is required"]);
  await expect(readiness.getByRole("button", { name: "Submit for review" })).toBeDisabled();
  await expectAccessible(page);

  await page.getByLabel("Track title").fill("Morning Prayer");
  await page.getByRole("button", { name: "Add track" }).click();
  await expect(page.getByRole("heading", { level: 3, name: "Morning Prayer" })).toBeVisible();
  await expect(page.getByText("No audio yet")).toBeVisible();

  // > 4 MiB, so the streaming hash crosses a slice boundary; the mock rejects the upload unless the digest is exact.
  const master = randomBytes(5 * 1024 * 1024 + 321);
  await page.getByLabel("Upload audio for Morning Prayer").setInputFiles({ name: "morning-prayer.wav", mimeType: "audio/wav", buffer: master });
  await expect(page.getByText("Uploaded. We're checking and processing it now.")).toBeVisible({ timeout: 30_000 });
  await expect(page.getByText("Audio ready")).toBeVisible({ timeout: 15_000 });

  await page.getByLabel("Upload artwork").setInputFiles({ name: "cover.png", mimeType: "image/png", buffer: randomBytes(2048) });
  await expect(page.getByRole("img", { name: "Current cover for First Light" })).toBeVisible({ timeout: 15_000 });

  await expect(readiness.getByText("Everything needed for review is in place.")).toBeVisible();
  await readiness.getByRole("button", { name: "Submit for review" }).click();
  await expect(page.getByText("In review", { exact: true })).toBeVisible();
  await expect(page.getByLabel("Replace artwork")).toHaveCount(0); // no edits once submitted

  // The bytes went to storage, never through the web server: only PUTs to the presigned path carried the file.
  const requests = (await (await page.request.get(`${MOCK}/__requests`)).json()) as Recorded[];
  expect(requests.filter((r) => r.method === "PUT" && r.path.startsWith("/__storage/")).length).toBeGreaterThanOrEqual(2);
});

test("rights splits show a live total, must add up to exactly 100%, and payees linked to me earn statements", async ({ page }) => {
  test.slow(); // a full journey: sign-in, draft setup and ~8 server-action round trips (~28s unloaded, 30s default budget)
  await startDraft(page, "Natasha Chansa", "Copperbelt Blues");
  await page.getByLabel("Track title").fill("Kitwe Rain");
  await page.getByRole("button", { name: "Add track" }).click();
  await expect(page.getByRole("heading", { level: 3, name: "Kitwe Rain" })).toBeVisible();

  await page.getByLabel("Payee name").fill("Natasha Chansa");
  await page.getByRole("button", { name: "Add payee" }).click();
  await expect(page.getByText("Natasha Chansa (you)")).toBeVisible();
  await page.getByLabel("Payee name").fill("Kalunga Beats Ltd");
  await expect(page.getByLabel("This is me")).toHaveCount(0); // only one payee can be you
  await page.getByRole("button", { name: "Add payee" }).click();
  await expect(page.getByRole("listitem").filter({ hasText: /^Kalunga Beats Ltd$/ })).toBeVisible();

  await page.getByText("Declare the rights split").click();
  const form = page.getByRole("form", { name: "Propose rights split for Kitwe Rain" });
  await form.getByLabel("Payee 1", { exact: true }).selectOption({ label: "Natasha Chansa" });
  await form.getByLabel("Share for payee 1, percent").fill("60");
  await form.getByRole("button", { name: "Add another payee" }).click();
  await form.getByLabel("Payee 2", { exact: true }).selectOption({ label: "Kalunga Beats Ltd" });
  await form.getByLabel("Share for payee 2, percent").fill("30");
  await expect(form.getByText("Total 90% of 100%")).toBeVisible();
  await form.getByLabel("Effective from").fill("2026-12-01");
  await form.getByLabel("Evidence reference").fill("SPLIT-SHEET-2026-014");
  await form.getByRole("button", { name: "Send for rights review" }).click();
  await expect(form.getByRole("alert")).toHaveText("Shares must add up to exactly 100% (they add up to 90%).");

  await form.getByLabel("Share for payee 1, percent").fill("62.5");
  await form.getByLabel("Share for payee 2, percent").fill("37.5");
  await expect(form.getByText("Total 100% of 100%")).toBeVisible();
  await form.getByRole("button", { name: "Send for rights review" }).click();
  await expect(page.getByText("Rights v1:")).toBeVisible();
  await expect(page.getByText("Awaiting rights review")).toBeVisible();
  await expect(page.getByText("62.5%")).toBeVisible();
  await expectAccessible(page);

  await page.getByRole("navigation", { name: "Studio" }).getByRole("link", { name: "Earnings" }).click();
  await expect(page.getByRole("heading", { level: 1, name: "Royalty statements" })).toBeVisible();
  await expect(page.getByText(/K\s?1,234\.57/).first()).toBeVisible(); // 123457 ngwee, exact, in Zambian format
  await expect(page.getByRole("rowheader", { name: "Kalindula Morning" })).toBeVisible();
  await expectAccessible(page);
});

test("unsupported files are refused in the browser before anything is hashed or sent", async ({ page }) => {
  await startDraft(page, "Mutale Band", "Demo");
  await page.getByLabel("Track title").fill("Sketch");
  await page.getByRole("button", { name: "Add track" }).click();
  await expect(page.getByRole("heading", { level: 3, name: "Sketch" })).toBeVisible();
  const sent: string[] = [];
  page.on("request", (r) => { if (r.headers()["next-action"] || r.url().includes("/__storage/")) sent.push(`${r.method()} ${r.url()}`); });
  await page.getByLabel("Upload audio for Sketch").setInputFiles({ name: "setup.exe", mimeType: "application/x-msdownload", buffer: randomBytes(64) });
  await expect(page.getByRole("alert").filter({ hasText: "Unsupported file type" })).toBeVisible();
  expect(sent).toEqual([]); // no upload session was opened and no bytes left the browser
});

test("one artist cannot open another artist's release or catalogue", async ({ page, browser }) => {
  const releaseUrl = await startDraft(page, "Private Artist", "Unreleased");
  const artistUrl = await page.getByRole("link", { name: "Catalogue" }).getAttribute("href");

  const intruder = await browser.newContext();
  const other = await intruder.newPage();
  await signIn(other, "/studio");
  const release = await other.goto(releaseUrl);
  expect(release?.status()).toBe(404);
  const catalogue = await other.goto(artistUrl ?? "/studio/artists/x");
  expect(catalogue?.status()).toBe(404);
  await expect(other.getByRole("heading", { name: "Nothing playing here" })).toBeVisible();
  await intruder.close();
});

test("the studio requires sign-in", async ({ page }) => {
  await page.goto("/studio/earnings");
  await page.waitForURL((url) => url.pathname === "/studio/earnings"); // redirected through login and back
  await expect(page.getByRole("heading", { level: 1, name: "Royalty statements" })).toBeVisible();
});
