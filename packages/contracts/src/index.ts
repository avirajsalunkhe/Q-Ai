export * from "./generated/contracts.js";
export * from "./schemas.js";
export * from "./validator.js";
export * from "./job-states.js";
export * from "./streams.js";

/** HTTP headers shared by every Q-AI service. */
export const HEADERS = Object.freeze({
  correlationId: "X-Correlation-Id",
  internalToken: "X-Qai-Internal-Token",
  idempotencyKey: "Idempotency-Key",
  workerId: "X-Qai-Worker-Id",
});
