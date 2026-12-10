/**
 * First redaction pass over everything the explorer captures (the backend applies a second pass). Removes secrets
 * and obvious personal data from text before it leaves the worker or reaches AI processing. Field values are never
 * captured in the first place.
 */
const RULES: Array<[RegExp, string]> = [
  [/\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}/gi, "$1 [REDACTED]"],
  [
    /\beyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}/g,
    "[REDACTED_JWT]",
  ],
  [/\bsk-[A-Za-z0-9_-]{12,}/g, "[REDACTED_KEY]"],
  [/\b(AKIA|ASIA)[A-Z0-9]{16}\b/g, "[REDACTED_KEY]"],
  [/\bgh[pousr]_[A-Za-z0-9]{20,}/g, "[REDACTED_KEY]"],
  [/\bxox[abprs]-[A-Za-z0-9-]{10,}/g, "[REDACTED_KEY]"],
  [/(:\/\/[^/\s:@"']+:)[^@\s/"']+@/gi, "$1[REDACTED]@"],
  [
    /\b(password|passwd|pwd|secret|token|api[_-]?key|access[_-]?key|session[_-]?id|csrf[_-]?token)(\s*[=:]\s*)("[^"]*"|'[^']*'|[^\s&;,<>"']+)/gi,
    "$1$2[REDACTED]",
  ],
  [/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g, "[EMAIL]"],
  [
    /\b[A-Z]{2}\d{2}(?:[ ]?[A-Z0-9]{4}){3,7}(?:[ ]?[A-Z0-9]{1,4})?\b/g,
    "[IBAN]",
  ],
  [/\b(?:\d[ -]?){12,18}\d\b/g, "[NUMBER]"],
  [/\b\d{9,}\b/g, "[NUMBER]"],
  [
    /(?<![\w-])(?:\+\d{1,3}[ .-]?)?(?:\(\d{2,4}\)[ .-]?)?\d{3,4}[ .-]\d{3,4}(?:[ .-]\d{2,4})?(?![\w-])/g,
    "[PHONE]",
  ],
];

export function redact(text: string): string {
  let out = text;
  for (const [pattern, replacement] of RULES)
    out = out.replace(pattern, replacement);
  return out;
}

/** Same detection, as a test for "this text holds personal data or a secret" (used to mask screenshots). */
export function looksSensitive(text: string): boolean {
  return redact(text) !== text;
}

/**
 * Structural skeleton of a JSON value: key names and value types only, never values. Bounded in depth, keys and
 * array items; key names that look like data (emails, numbers) are replaced.
 */
export function jsonShape(value: unknown, depth = 0): unknown {
  if (value === null) return "null";
  if (Array.isArray(value))
    return depth >= 4 || value.length === 0
      ? ["unknown"]
      : [jsonShape(value[0], depth + 1)];
  if (typeof value === "object") {
    if (depth >= 4) return "object";
    const out: Record<string, unknown> = {};
    for (const key of Object.keys(value as Record<string, unknown>).slice(
      0,
      50,
    )) {
      const safeKey = looksSensitive(key) ? "[key]" : key.slice(0, 64);
      out[safeKey] = jsonShape(
        (value as Record<string, unknown>)[key],
        depth + 1,
      );
    }
    return out;
  }
  return typeof value;
}
