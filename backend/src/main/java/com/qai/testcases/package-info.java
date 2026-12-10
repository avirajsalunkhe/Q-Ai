/**
 * Module {@code testcases}: Human-readable test cases with immutable version history.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> test_cases, test_case_versions.
 *
 * <p><b>May depend on:</b> common, configuration, projects, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.testcases;
