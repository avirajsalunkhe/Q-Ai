/**
 * Module {@code credentials}: Encrypted credentials for environments (envelope encryption, rotation). Plaintext never persisted or logged.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> credentials.
 *
 * <p><b>May depend on:</b> common, configuration, projects, environments, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.credentials;
