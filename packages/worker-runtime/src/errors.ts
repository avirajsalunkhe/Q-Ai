import type { ErrorInfo } from "@qai/contracts";

/** Throw from a handler to fail the attempt but allow the backend's retry policy to re-queue it. */
export class RetryableJobError extends Error {
  constructor(
    readonly code: string,
    message: string,
    readonly details?: Record<string, unknown>,
  ) {
    super(message);
    this.name = "RetryableJobError";
  }
}

/** Throw from a handler to fail the job permanently (it is dead-lettered without retry). */
export class PermanentJobError extends Error {
  constructor(
    readonly code: string,
    message: string,
    readonly details?: Record<string, unknown>,
  ) {
    super(message);
    this.name = "PermanentJobError";
  }
}

const CODE = /^[A-Z][A-Z0-9_]{2,63}$/;

/** Maps any thrown value to the ErrorInfo contract. Unknown errors are treated as retryable (transient by default). */
export function toErrorInfo(err: unknown): ErrorInfo {
  if (err instanceof RetryableJobError || err instanceof PermanentJobError) {
    return {
      code: CODE.test(err.code) ? err.code : "HANDLER_ERROR",
      message: truncate(err.message),
      retryable: err instanceof RetryableJobError,
      ...(err.details ? { details: err.details } : {}),
    };
  }
  const message = err instanceof Error ? err.message : String(err);
  return { code: "HANDLER_ERROR", message: truncate(message), retryable: true };
}

function truncate(s: string): string {
  return s.length > 2000 ? `${s.slice(0, 1997)}...` : s;
}
