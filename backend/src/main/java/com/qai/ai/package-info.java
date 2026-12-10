/**
 * Module {@code ai}: AI provider abstraction (model clients, prompt templates, token/cost accounting, rate limits).
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> ai_usage.
 *
 * <p><b>May depend on:</b> common, configuration, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.ai;
