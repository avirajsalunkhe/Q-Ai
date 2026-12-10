/**
 * Module {@code ai}: AI provider abstraction (model clients, prompt templates, token/cost accounting, rate limits).
 *
 * <p><b>Status:</b> Phase 4: provider/model catalogue with administrator data-sharing approval, project AI policy,
 * budget reservations and settlement, project-scoped response cache. Provider calls run in the AI engine.
 *
 * <p><b>Owns tables:</b> ai_usage, ai_providers, ai_models, project_ai_policies, ai_budget_reservations,
 * ai_response_cache.
 *
 * <p><b>May depend on:</b> common, configuration, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.ai;
