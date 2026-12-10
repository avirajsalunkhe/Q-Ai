/**
 * Module {@code environments}: Environments (DEV, QA, STAGING, PROD, custom) and the outbound network policy: allowed domains, SSRF guard, administrator-approved private network allowlist, production mutation guard.
 *
 * <p><b>Status:</b> implemented in Phase 2; see docs/IMPLEMENTATION_STATUS.md.
 *
 * <p><b>Owns tables:</b> environments, network_allowlist.
 *
 * <p><b>May depend on:</b> common, configuration, projects, audit, events. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.environments;
