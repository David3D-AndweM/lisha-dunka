/**
 * Post-login destinations must stay on this site. Browsers strip tabs and newlines from URLs and treat "\" as "/",
 * so "/\t/evil.example" or "/\\evil.example" would become a protocol-relative redirect: the check therefore refuses
 * control characters, whitespace and backslashes outright, then confirms with the WHATWG parser that the path
 * resolves to the same origin without collapsing into "//host". The original string is returned unchanged.
 */
const PROBE_ORIGIN = "https://return-to.invalid";
/** C0/C1 controls, space, DEL, backslash and Unicode whitespace (which URL parsers may strip or normalise). */
function hasUnsafeCharacter(value: string): boolean {
  for (const character of value) {
    const code = character.codePointAt(0) ?? 0;
    if (code <= 0x20 || (code >= 0x7f && code <= 0xa0) || character === "\\" || /\s/u.test(character) || code === 0x200b || code === 0xfeff) return true;
  }
  return false;
}
/** Percent-encoded "/", "\" or control characters in the path could be decoded into one of the above downstream. */
const ENCODED_SEPARATOR_OR_CONTROL = /%(?:2f|5c|[01][0-9a-f]|7f)/i;

export function safeReturnTo(value: string | null | undefined): string {
  if (!value || !value.startsWith("/") || value.startsWith("//") || hasUnsafeCharacter(value)) return "/";
  let url: URL;
  try {
    url = new URL(value, PROBE_ORIGIN);
  } catch {
    return "/";
  }
  const escapesOrigin = url.origin !== PROBE_ORIGIN || url.pathname.startsWith("//");
  return escapesOrigin || ENCODED_SEPARATOR_OR_CONTROL.test(url.pathname) ? "/" : value;
}
