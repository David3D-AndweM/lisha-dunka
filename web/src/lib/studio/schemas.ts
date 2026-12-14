import { z } from "zod";
import type { ActionResult } from "./errors";

/**
 * Boundary validation for studio Server Actions. Every Server Action is a publicly reachable POST endpoint, so every
 * argument is untrusted even though our own forms produce it. The backend re-validates everything; these schemas give
 * the artist precise feedback without a round trip and refuse garbage before it reaches the API.
 *
 * Messages are written for artists. Each action reports its first invalid field, in form order.
 */

export const TOTAL_BASIS_POINTS = 10_000;
export const MAX_SPLITS = 50;
export const MAX_TERRITORIES = 250;
export const RELEASE_TYPES = ["SINGLE", "EP", "ALBUM"] as const;
export type ReleaseType = (typeof RELEASE_TYPES)[number];

const ISRC_PATTERN = /^[A-Z]{2}[A-Z0-9]{3}[0-9]{7}$/;
const TERRITORY_PATTERN = /^[A-Z]{2}$/;
const ISO_DATE_PATTERN = /^\d{4}-\d{2}-\d{2}$/;
/** A percentage with at most two decimals is exactly representable in basis points. */
const PERCENT_PATTERN = /^\d{1,3}(?:\.\d{1,2})?$/;
const TRACK_NUMBER_PATTERN = /^\d{1,3}$/;
const SHA256_HEX_PATTERN = /^[0-9a-f]{64}$/;
const MAX_TRACK_NUMBER = 500;
const MAX_CONTENT_TYPE_LENGTH = 100;

/** Form fields arrive as strings, Files or nothing; anything that is not a string is treated as empty. */
const asText = (value: unknown): string => (typeof value === "string" ? value.trim() : "");
const text = <T extends z.ZodType>(schema: T) => z.preprocess(asText, schema);

const uuid = text(z.string().toLowerCase().pipe(z.uuid({ error: "Invalid identifier." })));

function name(label: string, max: number) {
  return text(
    z
      .string()
      .transform((v) => v.replace(/\s+/g, " "))
      .pipe(
        z
          .string()
          .min(1, { error: `${label} is required.` })
          .max(max, { error: `${label} must be at most ${max} characters.` }),
      ),
  );
}

const releaseType = text(z.string().toUpperCase().pipe(z.enum(RELEASE_TYPES, { error: "Choose single, EP or album." })));

/** Comma- or space-separated ISO 3166-1 alpha-2 codes, de-duplicated and sorted. */
const territories = text(
  z.string().transform((value, ctx) => {
    const codes = value.toUpperCase().split(/[\s,]+/).filter(Boolean);
    const invalid = codes.filter((code) => !TERRITORY_PATTERN.test(code));
    const unique = [...new Set(codes)].sort();
    const problem =
      codes.length === 0 ? "Add at least one territory, for example ZM."
      : invalid.length > 0 ? `Not a two-letter country code: ${invalid.join(", ")}.`
      : unique.length > MAX_TERRITORIES ? `At most ${MAX_TERRITORIES} territories.`
      : null;
    if (problem) {
      ctx.issues.push({ code: "custom", message: problem, input: value });
      return z.NEVER;
    }
    return unique;
  }),
);

const TRACK_NUMBER_ERROR = `Track number must be a whole number from 1 to ${MAX_TRACK_NUMBER}.`;
const trackNumber = text(
  z
    .string()
    .regex(TRACK_NUMBER_PATTERN, { error: TRACK_NUMBER_ERROR })
    .transform(Number)
    .pipe(z.number().int().min(1, { error: TRACK_NUMBER_ERROR }).max(MAX_TRACK_NUMBER, { error: TRACK_NUMBER_ERROR })),
);

/** Optional ISRC; hyphens are accepted on input (CC-XXX-YY-NNNNN) and stripped. */
const isrc = text(
  z
    .string()
    .transform((v) => v.toUpperCase().replace(/-/g, ""))
    .pipe(z.union([z.literal("").transform(() => null), z.string().regex(ISRC_PATTERN, { error: "ISRC must look like ZMABC2600001 (12 characters)." })])),
);

function isRealDate(value: string): boolean {
  const date = new Date(`${value}T00:00:00Z`);
  return !Number.isNaN(date.getTime()) && date.toISOString().startsWith(value);
}

function requiredDate(label: string) {
  return text(
    z
      .string()
      .min(1, { error: `${label} is required.` })
      .regex(ISO_DATE_PATTERN, { error: `${label} must be a date.` })
      .refine(isRealDate, { error: `${label} must be a real date.` }),
  );
}

/** "12.5" -> 1250 basis points, exactly (no floating point), or null when it is not a valid share. */
export function basisPointsOf(value: unknown): number | null {
  const v = asText(value);
  if (!PERCENT_PATTERN.test(v)) return null;
  const [whole = "", fraction = ""] = v.split(".");
  const bps = Number(whole) * 100 + Number(fraction.padEnd(2, "0"));
  return bps >= 1 && bps <= TOTAL_BASIS_POINTS ? bps : null;
}

export function formatBasisPoints(bps: number): string {
  const whole = Math.floor(bps / 100);
  const fraction = bps % 100;
  return fraction === 0 ? `${whole}%` : `${whole}.${String(fraction).padStart(2, "0").replace(/0$/, "")}%`;
}

export interface Split {
  readonly partyId: string;
  readonly basisPoints: number;
}

type SplitsResult = { readonly splits: Split[] } | { readonly problem: string };

/** Parallel lists of payee ids and percentages: blank rows ignored, every payee once, shares totalling exactly 100%. */
function toSplits(partyIds: readonly unknown[], percents: readonly unknown[]): SplitsResult {
  if (partyIds.length !== percents.length) return { problem: "Each payee needs a share." };
  const splits: Split[] = [];
  for (const [index, rawParty] of partyIds.entries()) {
    const rawPercent = percents[index];
    if (asText(rawParty) === "" && asText(rawPercent) === "") continue;
    const party = uuid.safeParse(rawParty);
    if (!party.success) return { problem: "Choose a payee for every share." };
    if (!PERCENT_PATTERN.test(asText(rawPercent))) return { problem: "Use a percentage with at most two decimals." };
    const basisPoints = basisPointsOf(rawPercent);
    if (basisPoints === null) return { problem: "Each share must be between 0.01% and 100%." };
    splits.push({ partyId: party.data, basisPoints });
  }
  if (splits.length === 0) return { problem: "Add at least one payee." };
  if (splits.length > MAX_SPLITS) return { problem: `At most ${MAX_SPLITS} payees.` };
  if (new Set(splits.map((s) => s.partyId)).size !== splits.length) return { problem: "A payee may appear only once." };
  const total = splits.reduce((sum, s) => sum + s.basisPoints, 0);
  if (total !== TOTAL_BASIS_POINTS) return { problem: `Shares must add up to exactly 100% (they add up to ${formatBasisPoints(total)}).` };
  return { splits };
}

const list = (value: unknown): unknown[] => (Array.isArray(value) ? value : value === undefined ? [] : [value]);

/* ---------- Action inputs ---------- */

export const createArtistInput = z.object({ name: name("Artist name", 200) });

export const createReleaseInput = z.object({
  artistId: uuid,
  title: name("Title", 300),
  type: releaseType,
  territories,
});

export const addRecordingInput = z.object({
  releaseId: uuid,
  trackNumber,
  title: name("Track title", 300),
  isrc,
});

export const createPartyInput = z.object({
  releaseId: uuid,
  displayName: name("Payee name", 200),
  linkToMe: z.unknown().optional().transform((v) => v === "on"),
});

export const proposeRightsInput = z
  .object({
    releaseId: uuid,
    recordingId: uuid,
    territories,
    effectiveFrom: requiredDate("Start date"),
    evidenceRef: name("Evidence reference", 500),
    partyId: z.unknown().optional().transform(list),
    percent: z.unknown().optional().transform(list),
  })
  .transform(({ partyId, percent, ...rest }, ctx) => {
    const result = toSplits(partyId, percent);
    if ("problem" in result) {
      ctx.issues.push({ code: "custom", message: result.problem, input: { partyId, percent } });
      return z.NEVER;
    }
    return { ...rest, splits: result.splits };
  });

export const transitionInput = z.object({
  releaseId: uuid,
  transition: z.enum(["submit-review", "reopen"], { error: "Unknown action." }),
});

export const startUploadInput = z.strictObject({
  kind: z.enum(["audio", "artwork"], { error: "Unknown upload type." }),
  targetId: uuid,
  contentType: z.string({ error: "Invalid file type." }).min(1, { error: "Invalid file type." }).max(MAX_CONTENT_TYPE_LENGTH, { error: "Invalid file type." }),
  sizeBytes: z.number({ error: "Invalid file size." }).int({ error: "Invalid file size." }).min(1, { error: "Invalid file size." }).max(Number.MAX_SAFE_INTEGER, { error: "Invalid file size." }),
  sha256: z.string({ error: "Invalid checksum." }).regex(SHA256_HEX_PATTERN, { error: "Invalid checksum." }),
});
export type StartUploadInput = z.input<typeof startUploadInput>;

export const completeUploadInput = z.strictObject({ uploadSessionId: uuid, releaseId: uuid });

/* ---------- Parsing helpers ---------- */

const MALFORMED_MESSAGE = "The request was malformed. Reload the page and try again.";
const MALFORMED = { ok: false, message: MALFORMED_MESSAGE } as const;

/** Parses a plain object (Server Action arguments called from client code). */
export function parseInput<S extends z.ZodType>(schema: S, input: unknown): ActionResult<z.output<S>> {
  const result = schema.safeParse(input);
  if (result.success) return { ok: true, data: result.data };
  const first = result.error.issues[0];
  return first?.code === "invalid_type" && first.path.length === 0 ? MALFORMED : { ok: false, message: first?.message ?? MALFORMED_MESSAGE };
}

/** Parses submitted form fields; a field submitted more than once becomes a list. */
export function parseForm<S extends z.ZodType>(schema: S, form: FormData): ActionResult<z.output<S>> {
  const fields: Record<string, unknown> = {};
  for (const key of new Set(form.keys())) {
    const values = form.getAll(key);
    fields[key] = values.length === 1 ? values[0] : values;
  }
  return parseInput(schema, fields);
}

/** A route parameter as a canonical UUID, or null (the page then responds "not found"). */
export function idOf(value: unknown): string | null {
  const result = uuid.safeParse(value);
  return result.success ? result.data : null;
}
