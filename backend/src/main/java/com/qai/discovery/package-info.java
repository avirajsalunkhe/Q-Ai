/**
 * Module {@code discovery}: Autonomous exploration of environments: application model (modules, pages) and evidence.
 *
 * <p><b>Status:</b> Phase 3: AI Studio (preflight + QUEUED exploration.run request). Phase 5: application discovery
 * (exploration.discover on the automation worker): direct discovery requests, the worker-facing discovery API (context,
 * hash-verified evidence, page batches, manual sign-in), the knowledge graph with canonical module identities
 * ({@link com.qai.discovery.KnowledgeGraphService}) and evidence redaction. See docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> exploration_jobs, exploration_evidence, application_modules, module_aliases,
 * application_pages, page_urls, ui_elements, api_endpoints, graph_edges, page_access, auth_interactions.
 *
 * <p><b>May depend on:</b> common, configuration, orchestration, agents, projects (policies, AI limits), ai (usage), environments, credentials, artifacts, events, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.discovery;
