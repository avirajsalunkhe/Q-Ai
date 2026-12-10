/**
 * Module {@code testcases}: Structured test cases with stable ids and keys, immutable version history, lifecycle,
 * evidence links, scenario fingerprints and near-duplicate flags, and Excel/CSV/JSON export and validated import.
 *
 * <p><b>Status:</b> implemented in Phase 6.
 *
 * <p><b>Owns tables:</b> test_cases, test_case_versions, test_case_links, test_case_similarities.
 *
 * <p><b>May depend on:</b> common, configuration, projects, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.testcases;
