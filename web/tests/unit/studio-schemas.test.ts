import { describe, expect, it } from "vitest";
import {
  addRecordingInput,
  basisPointsOf,
  completeUploadInput,
  createArtistInput,
  createPartyInput,
  createReleaseInput,
  formatBasisPoints,
  idOf,
  parseForm,
  parseInput,
  proposeRightsInput,
  startUploadInput,
  transitionInput,
} from "@/lib/studio/schemas";

const A = "11111111-1111-4111-8111-111111111111";
const B = "22222222-2222-4222-8222-222222222222";
const SHA = "a".repeat(64);

function form(entries: Record<string, string | readonly string[]>): FormData {
  const data = new FormData();
  for (const [key, value] of Object.entries(entries)) {
    for (const v of typeof value === "string" ? [value] : value) data.append(key, v);
  }
  return data;
}

const rights = (overrides: Record<string, string | readonly string[]> = {}) =>
  form({
    releaseId: A,
    recordingId: B,
    territories: "ZM",
    effectiveFrom: "2026-01-01",
    evidenceRef: "Split sheet 7",
    partyId: [A, B],
    percent: ["62.5", "37.5"],
    ...overrides,
  });

describe("route identifiers", () => {
  it("accepts UUIDs case-insensitively, normalised to lower case", () => {
    expect(idOf(A)).toBe(A);
    expect(idOf(` ${A.toUpperCase()} `)).toBe(A);
  });

  it("rejects anything that is not a UUID", () => {
    for (const bad of ["", "../../admin", A.slice(0, -1), null, undefined, 42, [A]]) expect(idOf(bad), String(bad)).toBeNull();
  });
});

describe("artist and release forms", () => {
  it("collapses whitespace in names", () => {
    expect(parseForm(createArtistInput, form({ name: "  Copper   Skies " }))).toEqual({ ok: true, data: { name: "Copper Skies" } });
  });

  it("requires a name and bounds its length", () => {
    expect(parseForm(createArtistInput, form({ name: "   " }))).toEqual({ ok: false, message: "Artist name is required." });
    expect(parseForm(createArtistInput, form({}))).toEqual({ ok: false, message: "Artist name is required." });
    expect(parseForm(createArtistInput, form({ name: "x".repeat(201) }))).toEqual({ ok: false, message: "Artist name must be at most 200 characters." });
  });

  it("parses a release, de-duplicating and sorting territories", () => {
    expect(parseForm(createReleaseInput, form({ artistId: A, title: "Kitwe", type: "ep", territories: "zm, mw ZM" }))).toEqual({
      ok: true,
      data: { artistId: A, title: "Kitwe", type: "EP", territories: ["MW", "ZM"] },
    });
  });

  it("names the invalid territory codes and refuses unknown release types", () => {
    const base = { artistId: A, title: "Kitwe", type: "SINGLE" };
    expect(parseForm(createReleaseInput, form({ ...base, territories: "ZM, ZMB, 12" }))).toEqual({ ok: false, message: "Not a two-letter country code: ZMB, 12." });
    expect(parseForm(createReleaseInput, form({ ...base, territories: "" }))).toEqual({ ok: false, message: "Add at least one territory, for example ZM." });
    expect(parseForm(createReleaseInput, form({ ...base, type: "MIXTAPE", territories: "ZM" }))).toEqual({ ok: false, message: "Choose single, EP or album." });
  });

  it("reports the first invalid field in form order", () => {
    expect(parseForm(createReleaseInput, form({ artistId: "nope", title: "", type: "x", territories: "" }))).toEqual({ ok: false, message: "Invalid identifier." });
  });
});

describe("track form", () => {
  const track = (trackNumber: string, isrc = "") => form({ releaseId: A, trackNumber, title: "Kitwe Rain", isrc });

  it("parses whole track numbers from 1 to 500 and optional ISRCs with hyphens", () => {
    expect(parseForm(addRecordingInput, track("7", "zm-abc-26-00001"))).toEqual({
      ok: true,
      data: { releaseId: A, trackNumber: 7, title: "Kitwe Rain", isrc: "ZMABC2600001" },
    });
    expect(parseForm(addRecordingInput, track("1"))).toMatchObject({ ok: true, data: { isrc: null } });
  });

  it("rejects bad track numbers and ISRCs", () => {
    for (const bad of ["0", "501", "1.5", "-1", "", "1e2", " 7x"]) {
      expect(parseForm(addRecordingInput, track(bad)), bad).toEqual({ ok: false, message: "Track number must be a whole number from 1 to 500." });
    }
    expect(parseForm(addRecordingInput, track("1", "ZMABC26"))).toEqual({ ok: false, message: "ISRC must look like ZMABC2600001 (12 characters)." });
  });
});

describe("payee form", () => {
  it("links the payee to me only when the box is ticked", () => {
    expect(parseForm(createPartyInput, form({ releaseId: A, displayName: "Kalunga Beats Ltd" }))).toEqual({
      ok: true,
      data: { releaseId: A, displayName: "Kalunga Beats Ltd", linkToMe: false },
    });
    expect(parseForm(createPartyInput, form({ releaseId: A, displayName: "Me", linkToMe: "on" }))).toMatchObject({ ok: true, data: { linkToMe: true } });
    expect(parseForm(createPartyInput, form({ releaseId: A, displayName: "Me", linkToMe: "true" }))).toMatchObject({ ok: true, data: { linkToMe: false } });
  });
});

describe("rights split form", () => {
  it("converts shares to exact basis points and keeps payee order", () => {
    expect(parseForm(proposeRightsInput, rights({ partyId: [A, B, ""], percent: ["66.67", "33.33", ""] }))).toEqual({
      ok: true,
      data: {
        releaseId: A,
        recordingId: B,
        territories: ["ZM"],
        effectiveFrom: "2026-01-01",
        evidenceRef: "Split sheet 7",
        splits: [{ partyId: A, basisPoints: 6667 }, { partyId: B, basisPoints: 3333 }],
      },
    });
  });

  it("accepts a single payee at 100%", () => {
    expect(parseForm(proposeRightsInput, rights({ partyId: A, percent: "100" }))).toMatchObject({ ok: true, data: { splits: [{ partyId: A, basisPoints: 10_000 }] } });
  });

  it.each([
    [{ percent: ["60", "30"] }, "Shares must add up to exactly 100% (they add up to 90%)."],
    [{ partyId: [A, A], percent: ["50", "50"] }, "A payee may appear only once."],
    [{ partyId: ["", ""], percent: ["", ""] }, "Add at least one payee."],
    [{ partyId: ["", B], percent: ["50", "50"] }, "Choose a payee for every share."],
    [{ partyId: [A], percent: ["100", "1"] }, "Each payee needs a share."],
    [{ percent: ["62.555", "37.445"] }, "Use a percentage with at most two decimals."],
    [{ percent: ["0", "100"] }, "Each share must be between 0.01% and 100%."],
    [{ effectiveFrom: "2026-02-30" }, "Start date must be a real date."],
    [{ effectiveFrom: "" }, "Start date is required."],
    [{ evidenceRef: " " }, "Evidence reference is required."],
  ])("refuses %j", (overrides, message) => {
    expect(parseForm(proposeRightsInput, rights(overrides))).toEqual({ ok: false, message });
  });

  it("caps the number of payees", () => {
    const ids = Array.from({ length: 51 }, (_, i) => `11111111-1111-4111-8111-${String(i).padStart(12, "0")}`);
    expect(parseForm(proposeRightsInput, rights({ partyId: ids, percent: ids.map(() => "1") }))).toEqual({ ok: false, message: "At most 50 payees." });
  });
});

describe("release transitions", () => {
  it("offers only the artist-side transitions", () => {
    expect(parseForm(transitionInput, form({ releaseId: A, transition: "submit-review" }))).toEqual({ ok: true, data: { releaseId: A, transition: "submit-review" } });
    expect(parseForm(transitionInput, form({ releaseId: A, transition: "reopen" }))).toMatchObject({ ok: true });
    for (const bad of ["publish", "approve", ""]) {
      expect(parseForm(transitionInput, form({ releaseId: A, transition: bad })), bad).toEqual({ ok: false, message: "Unknown action." });
    }
  });
});

describe("upload inputs (called from the browser with plain objects)", () => {
  const upload = { kind: "audio", targetId: A, contentType: "audio/wav", sizeBytes: 5_000_000, sha256: SHA };

  it("accepts a well-formed request", () => {
    expect(parseInput(startUploadInput, upload)).toEqual({ ok: true, data: upload });
  });

  it.each([
    [{ kind: "video" }, "Unknown upload type."],
    [{ targetId: "x" }, "Invalid identifier."],
    [{ sizeBytes: 0 }, "Invalid file size."],
    [{ sizeBytes: 1.5 }, "Invalid file size."],
    [{ sizeBytes: "5" }, "Invalid file size."],
    [{ sizeBytes: Number.MAX_SAFE_INTEGER + 1 }, "Invalid file size."],
    [{ sha256: SHA.toUpperCase() }, "Invalid checksum."],
    [{ sha256: "a".repeat(63) }, "Invalid checksum."],
    [{ contentType: "x".repeat(101) }, "Invalid file type."],
    [{ contentType: "" }, "Invalid file type."],
  ])("refuses %j", (overrides, message) => {
    expect(parseInput(startUploadInput, { ...upload, ...overrides })).toEqual({ ok: false, message });
  });

  it("refuses non-objects and unknown keys", () => {
    for (const bad of [null, undefined, "x", 1, []]) expect(parseInput(startUploadInput, bad).ok, String(bad)).toBe(false);
    expect(parseInput(startUploadInput, { ...upload, extra: 1 }).ok).toBe(false);
  });

  it("requires both identifiers to confirm an upload", () => {
    expect(parseInput(completeUploadInput, { uploadSessionId: A, releaseId: B })).toEqual({ ok: true, data: { uploadSessionId: A, releaseId: B } });
    expect(parseInput(completeUploadInput, { uploadSessionId: A, releaseId: "x" })).toEqual({ ok: false, message: "Invalid identifier." });
  });
});

describe("percentages for the live split total", () => {
  it("converts percentages to basis points exactly, without floating point", () => {
    expect(basisPointsOf("33.33")).toBe(3333);
    expect(basisPointsOf("12.5")).toBe(1250);
    expect(basisPointsOf("100")).toBe(10_000);
    expect(basisPointsOf("0.01")).toBe(1);
    for (const bad of ["0", "100.01", "12.345", "-5", "abc", "", "1e2"]) expect(basisPointsOf(bad), bad).toBeNull();
  });

  it("formats basis points as a short percentage", () => {
    expect(formatBasisPoints(1250)).toBe("12.5%");
    expect(formatBasisPoints(1205)).toBe("12.05%");
    expect(formatBasisPoints(10_000)).toBe("100%");
    expect(formatBasisPoints(0)).toBe("0%");
  });
});
