/**
 * Module {@code analytics}: Quality analytics: pass rates, flakiness, coverage, AI cost dashboards (read models).
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> (read models only).
 *
 * <p><b>May depend on:</b> common, configuration, events. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.analytics;
