/** m:ss for track durations; empty for unknown. */
export function formatDuration(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || !Number.isFinite(ms) || ms < 0) return "";
  const total = Math.round(ms / 1000);
  const minutes = Math.floor(total / 60);
  const seconds = total % 60;
  return `${minutes}:${seconds.toString().padStart(2, "0")}`;
}

/** Compact listener counts for chart rows: 980, 1.5K, 2.3M. */
export function formatCount(value: number): string {
  if (value < 1000) return String(value);
  if (value < 1_000_000) return `${(value / 1000).toFixed(value < 10_000 ? 1 : 0).replace(/\.0$/, "")}K`;
  return `${(value / 1_000_000).toFixed(1).replace(/\.0$/, "")}M`;
}

/**
 * Money from integer minor units (as the ledger stores it), without floating-point division: the decimal string is
 * built exactly and Intl formats it as a string numeric literal. Currency decides its own minor-unit digits.
 */
export function formatMoney(amountMinor: number, currency: string, locale = "en-ZM"): string {
  if (!Number.isSafeInteger(amountMinor)) throw new RangeError("amountMinor must be a safe integer");
  const format = new Intl.NumberFormat(locale, { style: "currency", currency });
  const digits = format.resolvedOptions().maximumFractionDigits ?? 2;
  const negative = amountMinor < 0;
  const raw = String(Math.abs(amountMinor)).padStart(digits + 1, "0");
  const decimal = digits === 0 ? raw : `${raw.slice(0, -digits)}.${raw.slice(-digits)}`;
  return format.format(`${negative ? "-" : ""}${decimal}` as unknown as number);
}
