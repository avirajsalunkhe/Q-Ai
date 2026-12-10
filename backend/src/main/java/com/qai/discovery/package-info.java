/**
 * Module {@code discovery}: Autonomous exploration of environments: application model (modules, pages) and evidence.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> exploration_jobs, exploration_evidence, application_modules, application_pages.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, agents, environments, credentials, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.discovery;
