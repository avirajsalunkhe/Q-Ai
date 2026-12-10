/**
 * Module {@code agents}: AI agent tasks and attempts orchestrated within jobs.
 *
 * <p><b>Status:</b> Phase 4: lease-checked runtime API for the AI engine (task graph, attempts, reuse, context,
 * evidence) plus the agent monitor read model.
 *
 * <p><b>Owns tables:</b> agent_tasks, agent_attempts.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, ai, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.agents;
