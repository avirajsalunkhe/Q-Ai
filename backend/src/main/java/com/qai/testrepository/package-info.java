/**
 * Module {@code testrepository}: Executable test scripts, their versions and repository manifests (atomic, versioned snapshots).
 *
 * <p><b>Status:</b> implemented in Phase 7: the repository path policy, atomic versioned publication (journal,
 * head, recovery, rollback), the tree/file/version/compare read models and quarantined code.
 *
 * <p><b>Owns tables:</b> test_scripts, test_script_versions, test_script_cases, repository_manifests,
 * repository_publications, repository_heads, script_quarantine, change_sets.
 *
 * <p><b>May depend on:</b> common, configuration, testcases, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.testrepository;
