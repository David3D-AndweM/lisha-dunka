import { describe, expect, it, vi } from "vitest";
import { fetchInBatches, LOOKUP_BATCH } from "@/lib/api/batch";
import { likedAmong } from "@/lib/api/likes";
import { libraryCursor, playlistAfter } from "@/lib/api/paging";
import { responseHeadersFrom } from "@/lib/bff/response-headers";

const id = (n: number) => `00000000-0000-4000-8000-${n.toString().padStart(12, "0")}`;

describe("likedAmong", () => {
  it("asks once per batch of at most 100 distinct ids and merges the answers", async () => {
    const ids = Array.from({ length: 250 }, (_, i) => id(i));
    const lookup = vi.fn(async (batch: string[]) => batch.filter((_, i) => i % 2 === 0));
    const liked = await likedAmong(lookup, [...ids, ids[0] as string]);
    expect(lookup).toHaveBeenCalledTimes(3);
    expect(lookup.mock.calls.map(([batch]) => batch.length)).toEqual([LOOKUP_BATCH, LOOKUP_BATCH, 50]);
    expect(liked.size).toBe(125);
    expect(liked.has(id(0))).toBe(true);
    expect(liked.has(id(1))).toBe(false);
  });

  it("makes no request for an empty list", async () => {
    const lookup = vi.fn(async () => []);
    expect((await likedAmong(lookup, [])).size).toBe(0);
    expect(lookup).not.toHaveBeenCalled();
  });

  it("treats a failed batch as not liked instead of failing the page", async () => {
    const lookup = vi.fn(async (batch: string[]) => {
      if (batch.includes(id(0))) throw new Error("upstream 503");
      return batch;
    });
    const liked = await likedAmong(lookup, Array.from({ length: 150 }, (_, i) => id(i)));
    expect(liked.size).toBe(50);
    expect(liked.has(id(0))).toBe(false);
    expect(liked.has(id(149))).toBe(true);
  });

  it("ignores ids the backend did not ask about", async () => {
    const liked = await likedAmong(async () => [id(1), "not-asked"], [id(1)]);
    expect([...liked]).toEqual([id(1)]);
  });
});

describe("fetchInBatches", () => {
  const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

  it("keeps results in request order across batches, even when later batches answer first", async () => {
    const ids = Array.from({ length: 430 }, (_, i) => id(i));
    const { results, failed } = await fetchInBatches(async (batch) => {
      await sleep(batch.includes(id(0)) ? 30 : 1); // the first batch is the slowest
      return batch.map((value) => ({ id: value }));
    }, ids);
    expect(results.map((row) => row.id)).toEqual(ids);
    expect(failed).toEqual([]);
  });

  it("runs at most four lookups at once, so a long playlist cannot flood the API", async () => {
    let running = 0;
    let peak = 0;
    await fetchInBatches(async (batch) => {
      running += 1;
      peak = Math.max(peak, running);
      await sleep(5);
      running -= 1;
      return batch;
    }, Array.from({ length: 1000 }, (_, i) => id(i)));
    expect(peak).toBe(4);
  });

  it("reports the ids whose batch failed, and keeps the rest", async () => {
    const ids = Array.from({ length: 201 }, (_, i) => id(i));
    const { results, failed } = await fetchInBatches(async (batch) => {
      if (batch.includes(id(100))) throw new Error("boom");
      return batch;
    }, ids);
    expect(results).toHaveLength(101);
    expect(results).toContain(id(200));
    expect(failed).toEqual(ids.slice(100, 200));
  });

  it("treats a missing body as a failed batch, not an empty answer", async () => {
    const { results, failed } = await fetchInBatches(async () => undefined, [id(1)]);
    expect(results).toEqual([]);
    expect(failed).toEqual([id(1)]);
  });
});

describe("libraryCursor", () => {
  it.each(["MTcwMDAwMDAwMC4wOjAwMDAwMDAwLTAwMDAtNDAwMC04MDAwLTAwMDAwMDAwMDAwMQ", "abc_-09"])("accepts the opaque cursor %s", (value) => {
    expect(libraryCursor.safeParse(value).success).toBe(true);
  });
  it.each(["", "a b", "a/b", "x".repeat(201), "%2F", ["a", "b"], undefined])("refuses %j", (value) => {
    expect(libraryCursor.safeParse(value).success).toBe(false);
  });
});

describe("playlistAfter", () => {
  it.each([["0", 0], ["99", 99], ["9999", 9999]])("reads position %s", (value, expected) => {
    expect(playlistAfter.safeParse(value)).toEqual({ success: true, data: expected });
  });
  it.each(["-1", "1.5", "1e3", "abc", "", "0x10", "10000", ["1", "2"], undefined])("refuses %j", (value) => {
    expect(playlistAfter.safeParse(value).success).toBe(false);
  });
});

describe("responseHeadersFrom", () => {
  it("passes content type and a numeric Retry-After, and never lets the response be cached", () => {
    const headers = responseHeadersFrom(new Headers({ "content-type": "application/json", "retry-after": "17" }));
    expect(headers).toEqual({ "Content-Type": "application/json", "Cache-Control": "no-store", "Retry-After": "17" });
  });

  it("drops a Retry-After that is not a plain number of seconds", () => {
    for (const value of ["Wed, 21 Oct 2026 07:28:00 GMT", "-1", "999999", "17 ; x"]) {
      expect(responseHeadersFrom(new Headers({ "retry-after": value }))).not.toHaveProperty("Retry-After");
    }
  });

  it("cannot be handed a header value with a line break: the platform refuses it first", () => {
    expect(() => new Headers({ "retry-after": "17\r\nSet-Cookie: x=1" })).toThrow();
  });

  it("does not forward anything else from upstream", () => {
    const headers = responseHeadersFrom(new Headers({ "set-cookie": "a=b", "x-internal": "1", "content-type": "text/plain" }));
    expect(Object.keys(headers).sort()).toEqual(["Cache-Control", "Content-Type"]);
  });
});
