/**
 * Module {@code generation}: AI generation of test cases and scripts, proposed as change sets for review.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> generation_jobs, generation_results.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, agents, testcases, testrepository, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.generation;
