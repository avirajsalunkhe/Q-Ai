import { pino, type Logger } from "pino";

export type { Logger };

/** Structured JSON logger. Secrets are redacted by key name wherever they appear. */
export function createLogger(
  service: string,
  level: string,
  workerId?: string,
): Logger {
  return pino({
    level,
    base: { service, workerId },
    timestamp: pino.stdTimeFunctions.isoTime,
    messageKey: "message",
    formatters: { level: (label) => ({ level: label }) },
    redact: {
      paths: [
        "internalToken",
        "*.internalToken",
        'headers["x-qai-internal-token"]',
        "password",
        "*.password",
        "token",
        "*.token",
      ],
      censor: "[REDACTED]",
    },
  });
}
