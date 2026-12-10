/**
 * Module {@code maintenance}: intelligent maintenance of test assets (Phase 9). Turns change reports into selective
 * regeneration, locator repairs (validated through the script pipeline, auto-published only by policy), module
 * ownership upkeep, failure analysis (rules and optional AI, always inferences until a person confirms them), flaky
 * test history and quarantine, scheduled repository reconciliation and Git export.
 *
 * <p><b>Owns tables:</b> maintenance_policies, locator_repairs, failure_analyses, failure_analysis_requests,
 * flaky_tests, maintenance_processed_runs (writes change_sets proposals).
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, agents, discovery, testcases, testrepository,
 * generation, execution, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.maintenance;
