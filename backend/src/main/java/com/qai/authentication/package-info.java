/**
 * Module {@code authentication}: establishes who is calling.
 *
 * <p>Phase 1: service-to-service authentication for {@code /internal/**} with a shared token
 * ({@link com.qai.authentication.InternalApiTokenFilter}). Phase 2 adds user authentication (Spring Security,
 * sessions/JWT) for {@code /api/**}; see docs/SECURITY_MODEL.md.
 *
 * <p>Rules: may depend on {@code common} and {@code configuration}.
 */
package com.qai.authentication;
