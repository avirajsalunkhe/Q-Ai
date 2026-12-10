/**
 * Module {@code users}: User accounts: lifecycle (pending, active, disabled), Argon2id passwords, one-time activation and password-reset tokens.
 *
 * <p><b>Status:</b> implemented in Phase 2; see docs/IMPLEMENTATION_STATUS.md.
 *
 * <p><b>Owns tables:</b> users, user_tokens.
 *
 * <p><b>May depend on:</b> common, configuration, audit, events. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.users;
