/**
 * Module {@code authentication}: Platform sign-in: login, short-lived JWT access tokens, rotating refresh tokens, sessions, login/API rate limiting, Spring Security configuration, bootstrap administrator, internal service-token filter.
 *
 * <p><b>Status:</b> implemented in Phase 2; see docs/IMPLEMENTATION_STATUS.md.
 *
 * <p><b>Owns tables:</b> user_sessions, refresh_tokens.
 *
 * <p><b>May depend on:</b> common, configuration, users, authorization, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.authentication;
