/**
 * Module {@code scheduling}: Cron schedules that trigger execution runs.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> schedules.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, execution, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.scheduling;
