/**
 * Module {@code notifications}: In-app, e-mail and webhook notifications driven by domain events.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> notifications.
 *
 * <p><b>May depend on:</b> common, configuration, users, events. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.notifications;
