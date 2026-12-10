/**
 * Module {@code events}: domain events, the transactional outbox and Redis Streams publication, plus the
 * public system SSE stream.
 *
 * <ul>
 *   <li>{@link com.qai.events.DomainEventPublisher}: records an event in {@code application_events} and the
 *       outbox inside the caller's transaction.
 *   <li>{@link com.qai.events.OutboxService}: enqueues any stream message (e.g. job dispatch) transactionally.
 *   <li>{@code OutboxRelay}: relays committed outbox rows to Redis Streams (at-least-once).
 * </ul>
 *
 * <p>Rules: may depend on {@code common}, {@code configuration}. Must not depend on business modules.
 * {@code domain}, {@code internal} and {@code web} subpackages are private to this module.
 */
package com.qai.events;
