/**
 * Module {@code scheduling}: Cron schedules that trigger execution runs.
 *
 * <p><b>Status:</b> implemented in Phase 8 (cron schedules start execution runs).
 *
 * <p><b>Owns tables:</b> schedules.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, execution, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.scheduling;
