/**
 * Module {@code orchestration}: the durable job control plane used by every asynchronous feature (exploration,
 * generation, execution, maintenance).
 *
 * <ul>
 *   <li>MySQL {@code jobs} is authoritative: state machine ({@link com.qai.orchestration.api.JobState}), attempts,
 *       leases, idempotency keys, retry schedule, cancellation/pause tokens, dead-lettering.
 *   <li>Redis Streams only carry dispatch notifications (written through the transactional outbox). Workers must
 *       lease a job over the internal API before running it, so duplicate or stale messages are harmless.
 *   <li>Recovery: expired leases are re-queued (or dead-lettered when attempts are exhausted); queued jobs whose
 *       dispatch message was lost are re-dispatched.
 * </ul>
 *
 * <p>Public API for other modules: {@link com.qai.orchestration.JobService} and {@code api} types.
 * Rules: may depend on {@code common}, {@code configuration}, {@code events}, {@code audit}. {@code domain},
 * {@code internal} and {@code web} are private to this module.
 */
package com.qai.orchestration;
