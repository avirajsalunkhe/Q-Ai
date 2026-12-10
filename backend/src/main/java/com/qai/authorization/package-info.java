/**
 * Module {@code authorization}: Roles, permissions and project-level access decisions (RBAC). Enforces project isolation for every user-facing request.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> roles, permissions, user_roles, role_permissions.
 *
 * <p><b>May depend on:</b> common, configuration, users, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.authorization;
