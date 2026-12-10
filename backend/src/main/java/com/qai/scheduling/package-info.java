/**
 * Module {@code scheduling}: recurring (cron) and one-time schedules that start execution runs or re-explorations.
 *
 * <p><b>Status:</b> implemented in Phase 8; Phase 10 added kinds, one-time runs, a missed-occurrence policy and pause/resume.
 *
 * <p><b>Owns tables:</b> schedules.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, discovery, execution, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.scheduling;
