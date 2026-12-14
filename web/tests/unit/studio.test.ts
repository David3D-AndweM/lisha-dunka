import { createHash, randomBytes } from "node:crypto";
import { describe, expect, it } from "vitest";
import { idle, messageFor } from "@/lib/studio/errors";
import { HASH_CHUNK_BYTES, sha256OfFile } from "@/lib/studio/sha256";
import { checkFile, isTrustedUploadUrl } from "@/lib/studio/uploads";

const nodeSha = (data: Uint8Array) => createHash("sha256").update(data).digest("hex");

describe("streaming SHA-256 of a file", () => {
  const hashOf = (data: Uint8Array<ArrayBuffer>) => sha256OfFile(new Blob([data]));

  it.each([
    ["", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"],
    ["abc", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"],
    ["abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq", "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"],
  ])("matches the FIPS 180-4 vector for %j", async (input, expected) => {
    expect(await hashOf(new TextEncoder().encode(input))).toBe(expected);
  });

  it("matches node:crypto for every length around the padding boundaries", async () => {
    for (let length = 0; length <= 200; length++) {
      const data = randomBytes(length);
      expect(await hashOf(data), `length ${length}`).toBe(nodeSha(data));
    }
  });

  it("matches node:crypto when the file spans several read slices", async () => {
    for (const extra of [-1, 0, 1, HASH_CHUNK_BYTES - 1]) {
      const data = randomBytes(HASH_CHUNK_BYTES + extra);
      expect(await hashOf(data), `size ${data.length}`).toBe(nodeSha(data));
    }
  });

  it("hashes a file across slice boundaries and reports progress up to 1", async () => {
    const data = randomBytes(HASH_CHUNK_BYTES + 12_345);
    const progress: number[] = [];
    const digest = await sha256OfFile(new Blob([data]), (p) => progress.push(p));
    expect(digest).toBe(nodeSha(data));
    expect(progress).toEqual([HASH_CHUNK_BYTES / data.length, 1]);
  });

  it("stops when aborted", async () => {
    const controller = new AbortController();
    controller.abort();
    await expect(sha256OfFile(new Blob([randomBytes(10)]), undefined, controller.signal)).rejects.toThrow();
  });
});

describe("upload rules", () => {
  it("accepts supported types, inferring from the extension when the browser is vague", () => {
    expect(checkFile("audio", { name: "song.wav", type: "audio/wav", size: 10 })).toEqual({ ok: true, contentType: "audio/wav" });
    expect(checkFile("audio", { name: "Song.FLAC", type: "", size: 10 })).toEqual({ ok: true, contentType: "audio/flac" });
    expect(checkFile("artwork", { name: "cover.jpeg", type: "application/octet-stream", size: 10 })).toEqual({ ok: true, contentType: "image/jpeg" });
  });

  it("rejects empty, oversized and unsupported files before any hashing", () => {
    expect(checkFile("audio", { name: "a.wav", type: "audio/wav", size: 0 }).ok).toBe(false);
    expect(checkFile("audio", { name: "a.wav", type: "audio/wav", size: 500 * 1024 * 1024 + 1 }).ok).toBe(false);
    expect(checkFile("artwork", { name: "cover.gif", type: "image/gif", size: 10 }).ok).toBe(false);
    expect(checkFile("audio", { name: "virus.exe", type: "", size: 10 }).ok).toBe(false);
  });

  it("only trusts presigned URLs on the configured storage origin", () => {
    const origin = "https://uploads.example";
    expect(isTrustedUploadUrl("https://uploads.example/quarantine/k?X-Amz-Signature=abc", origin)).toBe(true);
    expect(isTrustedUploadUrl("https://evil.example/quarantine/k", origin)).toBe(false);
    expect(isTrustedUploadUrl("http://uploads.example/k", origin)).toBe(false);
    expect(isTrustedUploadUrl("https://user:pw@uploads.example/k", origin)).toBe(false);
    expect(isTrustedUploadUrl("not a url", origin)).toBe(false);
    expect(isTrustedUploadUrl("http://localhost:9000/k", "http://localhost:9000")).toBe(true);
  });
});

describe("API error messages", () => {
  it("shows validation and conflict messages with their details", () => {
    expect(messageFor(409, { code: "CONFLICT", message: "Release does not meet the required gates", details: { gate0: "release has no recordings" } })).toEqual({
      ok: false,
      message: "Release does not meet the required gates",
      details: ["release has no recordings"],
    });
  });

  it("never passes through text for other errors, and falls back on the status", () => {
    expect(messageFor(500, { code: "INTERNAL", message: "NullPointerException at Foo.kt:12" })).toEqual({ ok: false, message: "Something went wrong. Try again." });
    expect(messageFor(403, null).ok).toBe(false);
    expect(messageFor(403, null)).toMatchObject({ message: "You don't have access to this artist's catalogue." });
    expect(messageFor(503, "<html>")).toMatchObject({ message: "A service we depend on is unavailable. Try again shortly." });
    expect(messageFor(400, { message: "x".repeat(301) })).toMatchObject({ message: "The request could not be completed." });
    expect(idle.ok).toBe(false);
  });
});
