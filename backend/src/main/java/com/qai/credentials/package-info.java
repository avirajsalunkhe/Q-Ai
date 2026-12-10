/**
 * Module {@code credentials}: Credential vault (AES-256-GCM envelope encryption, masked display, rotation, revocation, audited reveal to leased jobs) and application authentication profiles.
 *
 * <p><b>Status:</b> implemented in Phase 2; see docs/IMPLEMENTATION_STATUS.md.
 *
 * <p><b>Owns tables:</b> credentials, auth_profiles.
 *
 * <p><b>May depend on:</b> common, configuration, projects, environments, audit, orchestration. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.credentials;
