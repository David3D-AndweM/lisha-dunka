import AxeBuilder from "@axe-core/playwright";
import { expect, test, type Page } from "@playwright/test";

const MOCK = "http://localhost:4010";

async function expectAccessible(page: Page) {
  // See studio.spec.ts: Playwright's Firefox crashes when axe runs on a document React has updated, so scan a copy.
  const isFirefox = page.context().browser()?.browserType().name() === "firefox";
  const target = isFirefox ? await page.context().newPage() : page;
  if (isFirefox) await target.goto(page.url());
  try {
    const results = await new AxeBuilder({ page: target }).withTags(["wcag2a", "wcag2aa", "wcag21aa", "wcag22aa"]).analyze();
    expect(results.violations.map((v) => `${v.id}: ${v.nodes.map((n) => n.target.join(" ")).join("; ")}`)).toEqual([]);
  } finally {
    if (isFirefox) await target.close();
  }
}

/** Signs in and opens the queue. The mock keeps a queue per signed-in subject, so parallel projects never share state. */
async function openQueue(page: Page, path = "/finance/refunds") {
  await page.goto(`/auth/login?returnTo=${encodeURIComponent(path)}`);
  await page.waitForURL((url) => url.pathname === "/finance/refunds");
}

/**
 * Signs in and then withholds the refunds role from that person. The mock logs every request with the subject that
 * made it, and this filter is unique to this test, so the right person is denied even with other projects running.
 */
async function openQueueWithoutTheRole(page: Page) {
  const marker = "status=UNKNOWN";
  await openQueue(page, "/finance/refunds?status=UNKNOWN");

  const recorded = (await (await page.request.get(`${MOCK}/__requests`)).json()) as { query: string; subject: string | null }[];
  const subject = recorded.filter((r) => r.query.includes(marker) && r.subject).at(-1)?.subject;
  expect(subject, "the console called the API, so the mock recorded who asked").toBeTruthy();
  await page.request.post(`${MOCK}/__finance-access?granted=false&subject=${subject}`);
  await page.reload();
}

test.describe("refund queue", () => {
  test("a reviewer sees what is waiting, decides it, and the decision sticks", async ({ page }) => {
    await openQueue(page);

    await expect(page.getByRole("heading", { level: 1, name: "Refunds" })).toBeVisible();
    await expect(page.getByText(/waiting for a decision/).first()).toBeVisible();

    const underpaid = page.getByRole("article", { name: /K.300\.00/ });
    await expect(underpaid.getByText("Paid less than the order came to")).toBeVisible();
    await expect(underpaid.getByText("Refund for order 1a2b3c4d: paid K300.00, due K500.00")).toBeVisible();

    await underpaid.getByLabel(/why/i).fill("wallet underpaid; payer confirmed by phone");
    await underpaid.getByRole("button", { name: /approve/i }).click();

    // The queue is re-read from the API, so the refund now shows as sent, with no decision left to make.
    const sent = page.getByRole("article", { name: /K.300\.00/ });
    await expect(sent.getByText(/waiting for the provider/i)).toBeVisible();
    await expect(sent.getByRole("button", { name: /approve/i })).toHaveCount(0);
  });

  // Scans live in their own tests: on Firefox a Server Action submitted after an axe scan does not take effect
  // (see studio.spec.ts), so a journey that scans mid-way would be testing the scan, not the journey.
  test("the queue is accessible", async ({ page }) => {
    await openQueue(page);
    await expect(page.getByRole("article").first()).toBeVisible();
    await expectAccessible(page);
  });

  test("declining records the reason and moves no money", async ({ page }) => {
    await openQueue(page);
    const excess = page.getByRole("article", { name: /K.7\.50/ });

    await excess.getByLabel(/why/i).fill("buyer asked to keep it as credit");
    await excess.getByRole("button", { name: /decline/i }).click();

    const declined = page.getByRole("article", { name: /K.7\.50/ });
    await expect(declined.getByText(/declined/i).first()).toBeVisible();
    await expect(declined.getByText("buyer asked to keep it as credit")).toBeVisible();
  });

  test("a refund the provider could not pay can be proposed again", async ({ page }) => {
    await openQueue(page);
    const failed = page.getByRole("article", { name: /K.500\.00/ }).first();
    await expect(failed.getByText("wallet closed")).toBeVisible();

    await failed.getByLabel(/why/i).fill("payer gave a new number by phone");
    await failed.getByRole("button", { name: /try again/i }).click();

    // A second attempt appears, waiting for a decision, and is marked as the second try.
    await expect(page.getByText("Attempt 2")).toBeVisible();
    await expect(page.getByRole("button", { name: /approve/i }).first()).toBeVisible();
  });

  test("filters narrow the queue without losing the status in the URL", async ({ page }) => {
    await openQueue(page);
    await page.getByRole("link", { name: "Waiting", exact: true }).click();
    await page.waitForURL(/status=PROPOSED/);

    await expect(page.getByRole("link", { name: "Waiting", exact: true })).toHaveAttribute("aria-current", "page");
    await expect(page.getByRole("article")).toHaveCount(2);
    await expect(page.getByText("wallet closed")).toHaveCount(0);
  });

  // Mobile Safari does not move focus to buttons with Tab unless Full Keyboard Access is on, which is the platform's
  // behaviour, not this markup's: the same page passes on desktop Safari's engine settings in the other projects.
  test("the whole decision can be made from the keyboard", async ({ page, isMobile, browserName }) => {
    test.skip(isMobile && browserName === "webkit", "iOS Safari skips buttons when tabbing by default");
    await openQueue(page);
    const waiting = page.getByRole("article", { name: /K.300\.00/ });
    await waiting.getByLabel(/why/i).focus();
    await page.keyboard.type("checked against the wallet statement");
    await page.keyboard.press("Tab"); // the reason is followed by the action it applies to

    await expect(waiting.getByRole("button", { name: /approve/i })).toBeFocused();
    await page.keyboard.press("Enter");
    await expect(page.getByRole("article", { name: /K.300\.00/ }).getByText(/waiting for the provider/i)).toBeVisible();
  });

  test("an outcome announcement takes no space until there is something to announce", async ({ page }) => {
    await openQueue(page);
    const card = page.getByRole("article", { name: /K.300\.00/ });

    // The live regions stay mounted so screen readers announce into them, but an empty one must not push the layout.
    const gap = await card.evaluate((node) => {
      const buttons = node.querySelector(".refund__buttons") as HTMLElement;
      const padding = Number.parseFloat(getComputedStyle(node).paddingBottom);
      return Math.round(node.getBoundingClientRect().bottom - buttons.getBoundingClientRect().bottom - padding);
    });
    expect(gap, "space between the last button and the card edge, beyond its padding").toBeLessThanOrEqual(1);

    await card.getByLabel(/why/i).fill("x");
    await card.getByRole("button", { name: /approve/i }).click();
    await expect(page.getByRole("article", { name: /K.300\.00/ }).getByText(/waiting for the provider/i)).toBeVisible();
  });

  // One project only: the role is checked on the server, so the browser is irrelevant, and the helper below
  // identifies this session in the mock's shared request log — which only works if no sibling project is doing the
  // same thing at the same time (Playwright runs projects in parallel).
  test("someone without the refunds role is told, not shown the queue", async ({ page, browserName, isMobile }) => {
    test.skip(browserName !== "chromium" || isMobile, "server-side check; covered once");
    await openQueueWithoutTheRole(page);

    await expect(page.getByText(/for finance staff/i)).toBeVisible();
    await expect(page.getByRole("article")).toHaveCount(0);
    await expectAccessible(page);
  });
});
