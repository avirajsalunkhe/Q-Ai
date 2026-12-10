/**
 * Error taxonomy of the AI gateway. Messages are sanitized (no prompts, keys or provider payloads) because they
 * end up in Live Logs and agent task records.
 */
export type AiErrorCode =
  | "RATE_LIMITED"
  | "OVERLOADED"
  | "TIMEOUT"
  | "NETWORK"
  | "SERVER_ERROR"
  | "AUTHENTICATION"
  | "BAD_REQUEST"
  | "REFUSED"
  | "OUTPUT_TRUNCATED"
  | "INVALID_OUTPUT"
  | "BUDGET_EXHAUSTED"
  | "CIRCUIT_OPEN"
  | "NO_PROVIDER"
  | "TOOL_DENIED"
  | "BACKEND_ERROR"
  | "CANCELLED";

/** Codes worth retrying on the same provider. */
const RETRYABLE: ReadonlySet<AiErrorCode> = new Set([
  "RATE_LIMITED",
  "OVERLOADED",
  "TIMEOUT",
  "NETWORK",
  "SERVER_ERROR",
]);

/** Codes after which another (approved) provider may be tried. */
const FALLBACK: ReadonlySet<AiErrorCode> = new Set([
  "RATE_LIMITED",
  "OVERLOADED",
  "TIMEOUT",
  "NETWORK",
  "SERVER_ERROR",
  "AUTHENTICATION",
  "CIRCUIT_OPEN",
  "REFUSED",
]);

export class AiError extends Error {
  constructor(
    readonly code: AiErrorCode,
    message: string,
    readonly retryAfterMs?: number,
    readonly providerStatus?: number,
  ) {
    super(message);
    this.name = "AiError";
  }

  get retryable(): boolean {
    return RETRYABLE.has(this.code);
  }

  get allowsFallback(): boolean {
    return FALLBACK.has(this.code);
  }

  /** Counts against the provider's circuit breaker (provider health, not our input). */
  get providerFault(): boolean {
    return RETRYABLE.has(this.code);
  }
}

/** Parses a Retry-After header value (seconds or HTTP date) into milliseconds, bounded to 2 minutes. */
export function retryAfterMs(
  value: string | null | undefined,
  now: number = Date.now(),
): number | undefined {
  if (!value) return undefined;
  const seconds = Number(value);
  const ms = Number.isFinite(seconds)
    ? seconds * 1000
    : Date.parse(value) - now;
  if (!Number.isFinite(ms) || ms < 0) return undefined;
  return Math.min(ms, 120_000);
}

/** Maps an HTTP status from a provider to the taxonomy. */
export function fromStatus(
  status: number | undefined,
  provider: string,
  retryAfter?: number,
): AiError {
  if (status === 429)
    return new AiError(
      "RATE_LIMITED",
      `${provider} rate limit`,
      retryAfter,
      status,
    );
  if (status === 529 || status === 503)
    return new AiError(
      "OVERLOADED",
      `${provider} overloaded`,
      retryAfter,
      status,
    );
  if (status === 401 || status === 403)
    return new AiError(
      "AUTHENTICATION",
      `${provider} rejected the credential`,
      undefined,
      status,
    );
  if (status === 408 || status === 504)
    return new AiError("TIMEOUT", `${provider} timed out`, retryAfter, status);
  if (status !== undefined && status >= 500)
    return new AiError(
      "SERVER_ERROR",
      `${provider} server error ${status}`,
      retryAfter,
      status,
    );
  if (status !== undefined && status >= 400)
    return new AiError(
      "BAD_REQUEST",
      `${provider} rejected the request (${status})`,
      undefined,
      status,
    );
  return new AiError("NETWORK", `${provider} unreachable`);
}

export function isAbort(err: unknown, signal?: AbortSignal): boolean {
  return (
    signal?.aborted === true ||
    (err instanceof Error &&
      (err.name === "AbortError" || err.name === "APIUserAbortError"))
  );
}
