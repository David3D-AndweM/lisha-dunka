/**
 * Upload rules mirrored from the backend (media module) so the artist learns about an unsupported or oversized file
 * before hashing hundreds of megabytes. The backend remains authoritative: it sniffs content and rejects anything
 * these checks let through.
 */
export type UploadKind = "audio" | "artwork";

interface UploadRule {
  readonly maxBytes: number;
  /** Canonical content type by lowercase file extension; used when the browser reports no or a vague type. */
  readonly byExtension: Readonly<Record<string, string>>;
  readonly accepted: ReadonlySet<string>;
  readonly accept: string;
  readonly label: string;
}

const MB = 1024 * 1024;

export const UPLOAD_RULES: Readonly<Record<UploadKind, UploadRule>> = {
  audio: {
    maxBytes: 500 * MB,
    byExtension: { wav: "audio/wav", flac: "audio/flac", aif: "audio/aiff", aiff: "audio/aiff", mp3: "audio/mpeg", m4a: "audio/mp4", mp4: "audio/mp4" },
    accepted: new Set(["audio/wav", "audio/x-wav", "audio/wave", "audio/flac", "audio/x-flac", "audio/aiff", "audio/x-aiff", "audio/mpeg", "audio/mp4", "audio/x-m4a"]),
    accept: ".wav,.flac,.aif,.aiff,.mp3,.m4a,audio/*",
    label: "WAV, FLAC, AIFF, MP3 or M4A, up to 500 MB",
  },
  artwork: {
    maxBytes: 20 * MB,
    byExtension: { jpg: "image/jpeg", jpeg: "image/jpeg", png: "image/png", webp: "image/webp" },
    accepted: new Set(["image/jpeg", "image/png", "image/webp"]),
    accept: ".jpg,.jpeg,.png,.webp,image/jpeg,image/png,image/webp",
    label: "Square JPEG, PNG or WebP, at least 1000 × 1000 px, up to 20 MB",
  },
};

export type FileCheck = { ok: true; contentType: string } | { ok: false; error: string };

export function checkFile(kind: UploadKind, file: { name: string; type: string; size: number }): FileCheck {
  const rule = UPLOAD_RULES[kind];
  if (file.size === 0) return { ok: false, error: "The file is empty." };
  if (file.size > rule.maxBytes) return { ok: false, error: `The file is too large. ${rule.label}.` };
  const declared = file.type.trim().toLowerCase();
  if (rule.accepted.has(declared)) return { ok: true, contentType: declared };
  const extension = file.name.toLowerCase().match(/\.([a-z0-9]+)$/)?.[1] ?? "";
  const inferred = rule.byExtension[extension];
  return inferred ? { ok: true, contentType: inferred } : { ok: false, error: `Unsupported file type. ${rule.label}.` };
}

/**
 * Refuses to send an artist's file anywhere but the configured storage origin, even if the API were compromised or
 * misconfigured into returning a foreign URL. HTTPS is required outside localhost.
 */
export function isTrustedUploadUrl(uploadUrl: string, uploadOrigin: string): boolean {
  try {
    const url = new URL(uploadUrl);
    const secure = url.protocol === "https:" || url.hostname === "localhost" || url.hostname === "127.0.0.1";
    return secure && url.origin === uploadOrigin && url.username === "" && url.password === "";
  } catch {
    return false;
  }
}
