import { expect, test, type Page } from "@playwright/test";

/**
 * Colour contrast of the semantic inks, measured from what the browser actually paints.
 *
 * Axe reports contrast as "incomplete" rather than a violation when it cannot resolve the background it sits on, so
 * a token that was never given a dark-theme value slipped through every scan: the eyebrow ink was at 2.1:1 in dark
 * mode on every page. This measures the pairs directly instead.
 */
const AA_NORMAL = 4.5;
/** WCAG 2.1: text at 24px, or 18.66px when bold, needs only 3:1. */
const AA_LARGE = 3;

const SAMPLES = [
  { name: "eyebrow", open: "/", selector: ".eyebrow" },
  { name: "hero lede", open: "/", selector: ".lede" },
  { name: "chart secondary text", open: "/", selector: ".chart__subtitle" },
  { name: "chart rank", open: "/", selector: ".chart__rank" },
] as const;

/** WCAG 2.1 relative luminance and contrast, from the pixels the browser paints for these colours. */
async function contrastOf(page: Page, selector: string): Promise<{ ratio: number; required: number; sample: string }> {
  return page.evaluate((css) => {
    const node = document.querySelector(css);
    if (!node) throw new Error(`no element matches ${css}`);

    const canvas = document.createElement("canvas");
    const ctx = canvas.getContext("2d", { willReadFrequently: true });
    if (!ctx) throw new Error("no 2d context");
    const paint = (colour: string): [number, number, number] => {
      ctx.clearRect(0, 0, 1, 1);
      ctx.fillStyle = colour;
      ctx.fillRect(0, 0, 1, 1);
      const data = ctx.getImageData(0, 0, 1, 1).data;
      return [data[0] as number, data[1] as number, data[2] as number];
    };
    const luminance = ([r, g, b]: [number, number, number]) => {
      const channel = (value: number) => {
        const v = value / 255;
        return v <= 0.03928 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4;
      };
      return 0.2126 * channel(r) + 0.7152 * channel(g) + 0.0722 * channel(b);
    };

    // The nearest ancestor that actually paints a background is what this text sits on.
    let behind: Element | null = node;
    let background = "";
    while (behind) {
      const value = getComputedStyle(behind).backgroundColor;
      if (value && !value.startsWith("rgba(0, 0, 0, 0)") && value !== "transparent") {
        background = value;
        break;
      }
      behind = behind.parentElement;
    }
    const style = getComputedStyle(node);
    const sizePx = Number.parseFloat(style.fontSize);
    const bold = Number.parseInt(style.fontWeight, 10) >= 700;
    const large = sizePx >= 24 || (bold && sizePx >= 18.66);
    const [light, dark] = [luminance(paint(style.color)), luminance(paint(background || "white"))].sort((a, b) => b - a) as [number, number];
    return {
      ratio: (light + 0.05) / (dark + 0.05),
      required: large ? 3 : 4.5,
      sample: `${style.color} on ${background}, ${sizePx}px${bold ? " bold" : ""}`,
    };
  }, selector);
}

for (const sample of SAMPLES) {
  test(`${sample.name} meets AA contrast`, async ({ page }) => {
    await page.goto(sample.open);
    const { ratio, required, sample: pair } = await contrastOf(page, sample.selector);
    expect([AA_NORMAL, AA_LARGE]).toContain(required);
    expect(ratio, `${sample.name}: ${pair} measured ${ratio.toFixed(2)}:1, needs ${required}:1`).toBeGreaterThanOrEqual(required);
  });
}
