import { describe, expect, it } from "vitest";
import { formatCount, formatDuration, formatMoney } from "@/lib/format";

describe("formatDuration", () => {
  it.each([
    [214000, "3:34"],
    [59_499, "0:59"],
    [59_500, "1:00"],
    [0, "0:00"],
  ])("formats %i ms as %s", (ms, expected) => expect(formatDuration(ms)).toBe(expected));

  it("is empty for unknown or invalid durations", () => {
    expect(formatDuration(null)).toBe("");
    expect(formatDuration(undefined)).toBe("");
    expect(formatDuration(-1)).toBe("");
    expect(formatDuration(Number.NaN)).toBe("");
  });
});

describe("formatCount", () => {
  it.each([
    [980, "980"],
    [1000, "1K"],
    [1520, "1.5K"],
    [12_400, "12K"],
    [2_300_000, "2.3M"],
  ])("formats %i as %s", (n, expected) => expect(formatCount(n)).toBe(expected));
});

describe("formatMoney", () => {
  it("formats integer minor units exactly, without float rounding", () => {
    expect(formatMoney(12345, "ZMW", "en-US").replace(/\s/g, " ")).toBe("ZMW 123.45"); // Intl uses a no-break space
    expect(formatMoney(5, "USD", "en-US")).toBe("$0.05");
    expect(formatMoney(-250, "USD", "en-US")).toBe("-$2.50");
    expect(formatMoney(9_007_199_254_740_991, "USD", "en-US")).toBe("$90,071,992,547,409.91");
  });

  it("respects currencies without minor units", () => {
    expect(formatMoney(1500, "JPY", "en-US")).toBe("¥1,500");
  });

  it("refuses non-integer amounts", () => {
    expect(() => formatMoney(1.5, "USD")).toThrow(RangeError);
  });
});
