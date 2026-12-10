/**
 * Module {@code execution}: Execution runs of test scripts against environments and per-script results.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> execution_runs, execution_results.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, testrepository, environments, credentials, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.execution;
