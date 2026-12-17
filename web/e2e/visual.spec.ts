import { expect, test, type Page } from "@playwright/test";

/**
 * Visual regression at the breakpoints the design must hold (320, 768, 1024, 1440) in both themes. Baselines are
 * per platform (font rasterisation differs): e2e/visual.spec.ts-snapshots/*-darwin.png are committed; CI ignores
 * screenshots until Linux baselines are generated in the official Playwright image (see README).
 * Update after an intended change: `npx playwright test --project=visual --update-snapshots`.
 */
const RELEASE = "22222222-2222-4222-8222-222222222222";
const PLAYLIST = "55555555-5555-4555-8555-555555555555";
const WIDTHS = [320, 768, 1024, 1440] as const;
const THEMES = ["light", "dark"] as const;

const SURFACES: { name: string; open: (page: Page) => Promise<void>; fullPage: boolean }[] = [
  { name: "home", open: async (page) => { await page.goto("/"); }, fullPage: true },
  { name: "release", open: async (page) => { await page.goto(`/releases/${RELEASE}`); }, fullPage: true },
  { name: "search", open: async (page) => { await page.goto("/search?q=copper"); }, fullPage: true },
  { name: "search-empty", open: async (page) => { await page.goto("/search?q=zzzz-no-match"); }, fullPage: true },
  // 100 rows: the first screen is what matters, and a full-page shot would be enormous.
  { name: "playlist", open: async (page) => { await page.goto(`/playlists/${PLAYLIST}`); }, fullPage: false },
  {
    name: "finance-refunds",
    open: async (page) => {
      await page.request.post("http://localhost:4010/__finance-access?granted=true");
      await page.goto(`/auth/login?returnTo=${encodeURIComponent("/finance/refunds")}`);
      await page.waitForURL((url) => url.pathname === "/finance/refunds");
    },
    fullPage: true,
  },
  {
    name: "studio-start",
    open: async (page) => {
      await page.goto(`/auth/login?returnTo=${encodeURIComponent("/studio")}`);
      await page.waitForURL((url) => url.pathname === "/studio");
    },
    fullPage: true,
  },
];

for (const theme of THEMES) {
  for (const width of WIDTHS) {
    for (const surface of SURFACES) {
      test(`${surface.name} at ${width}px, ${theme}`, async ({ page }) => {
        await page.setViewportSize({ width, height: 900 });
        await page.emulateMedia({ colorScheme: theme, reducedMotion: "reduce" });
        await surface.open(page);
        await page.evaluate(() => document.fonts.ready);
        // No horizontal overflow at any width (rules: responsive, no page-level horizontal scroll).
        const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
        expect(overflow, "horizontal overflow in px").toBeLessThanOrEqual(0);
        await expect(page).toHaveScreenshot(`${surface.name}-${width}-${theme}.png`, {
          fullPage: surface.fullPage,
          animations: "disabled",
          caret: "hide",
        });
      });
    }
  }
}
