/**
 * Module {@code generation}: evidence-based test case generation (job generation.test-cases), requirement inputs
 * (user stories, acceptance criteria, business rules, CSV, OpenAPI), the generation policy, review of held drafts,
 * traceability and coverage, and Playwright script runs (jobs script.build and script.author; manual edits are
 * validated by the same pipeline before publication).
 *
 * <p><b>Status:</b> implemented in Phase 6 (test cases) and Phase 7 (scripts).
 *
 * <p><b>Owns tables:</b> generation_jobs, generation_results, requirement_sources, requirements, test_generation_policies,
 * script_runs.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, agents, testcases, testrepository, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.generation;
