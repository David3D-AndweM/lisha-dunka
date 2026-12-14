import { sha256 } from "@noble/hashes/sha2.js";
import { bytesToHex } from "@noble/hashes/utils.js";

/**
 * The upload API requires the file's SHA-256 up front, and audio masters can be hundreds of megabytes. WebCrypto's
 * `digest` needs the whole file in one buffer, which mobile browsers cannot afford, so the file is read in slices
 * into an incremental hash: memory stays at one slice. The hash itself is @noble/hashes (independently audited by
 * Cure53), not our own code.
 */
export const HASH_CHUNK_BYTES = 4 * 1024 * 1024;

export async function sha256OfFile(
  file: Blob,
  onProgress?: (fraction: number) => void,
  signal?: AbortSignal,
): Promise<string> {
  const hash = sha256.create();
  for (let offset = 0; offset < file.size; offset += HASH_CHUNK_BYTES) {
    signal?.throwIfAborted();
    const chunk = new Uint8Array(await file.slice(offset, offset + HASH_CHUNK_BYTES).arrayBuffer());
    hash.update(chunk);
    onProgress?.(Math.min(1, (offset + chunk.length) / file.size));
  }
  signal?.throwIfAborted();
  return bytesToHex(hash.digest());
}
