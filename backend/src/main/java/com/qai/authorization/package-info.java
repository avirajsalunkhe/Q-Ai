/**
 * Module {@code authorization}: RBAC: permission catalog, built-in and custom roles, global role grants, project membership, and the ProjectAccess decisions every endpoint enforces (non-members get 404).
 *
 * <p><b>Status:</b> implemented in Phase 2; see docs/IMPLEMENTATION_STATUS.md.
 *
 * <p><b>Owns tables:</b> roles, permissions, role_permissions, user_roles, project_members.
 *
 * <p><b>May depend on:</b> common, configuration, users, audit. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.authorization;
