import { describe, expect, it } from "vitest";
import { safeReturnTo } from "@/lib/auth/return-to";

const BASE = "https://app.lishadunka.example";

describe("post-login destination", () => {
  it.each([
    "/",
    "/library",
    "/search?q=kitwe&type=songs",
    "/studio/releases/22222222-2222-4222-8222-222222222222",
    "/releases/x#tracks",
    "/search?q=AC%2FDC",
  ])("keeps the same-site path %j", (path) => {
    expect(safeReturnTo(path)).toBe(path);
  });

  it.each([
    null,
    undefined,
    "",
    "library",
    "https://evil.example/",
    "//evil.example",
    "/\\evil.example",
    "\\\\evil.example",
    "/\t/evil.example",
    "/\n/evil.example",
    "/\r/evil.example",
    "\t//evil.example",
    "/%09/evil.example",
    "/%2F/evil.example",
    "/\u0000/x",
    "/\u007f",
    "/\u00a0/x",
    "/.//evil.example",
    "javascript:alert(1)",
  ])("refuses %j", (value) => {
    expect(safeReturnTo(value)).toBe("/");
  });

  it("never yields a destination that resolves off-site", () => {
    const hostile = ["/\t/a.example", "/ /a.example", "/\u000b/a.example", "/ /a.example", "/.//a.example", "/..//a.example"];
    for (const value of hostile) {
      expect(new URL(safeReturnTo(value), BASE).origin, JSON.stringify(value)).toBe(BASE);
    }
  });
});
