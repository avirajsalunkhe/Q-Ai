/**
 * Module {@code execution}: Execution runs of test scripts against environments and per-script results.
 *
 * <p><b>Status:</b> implemented in Phase 8 (selection, shards, results, artifacts, reports, CI tokens, limits).
 *
 * <p><b>Owns tables:</b> execution_runs, execution_shards, execution_tests, execution_results (attempts),
 * execution_artifacts, execution_limits, ci_tokens.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, notifications, testrepository, environments, credentials, testcases, projects, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.execution;
