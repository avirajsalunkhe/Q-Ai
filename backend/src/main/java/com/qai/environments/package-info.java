/**
 * Module {@code environments}: Environments of the application under test (base URLs, default environment).
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> environments.
 *
 * <p><b>May depend on:</b> common, configuration, projects, audit, events. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.environments;
