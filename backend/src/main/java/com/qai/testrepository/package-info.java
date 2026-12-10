/**
 * Module {@code testrepository}: Executable test scripts, their versions and repository manifests (atomic, versioned snapshots).
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> test_scripts, test_script_versions, repository_manifests, change_sets.
 *
 * <p><b>May depend on:</b> common, configuration, testcases, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.testrepository;
