package com.qai.common.security;

import java.util.Set;
import java.util.UUID;

/**
 * Authorization decisions for the current user. Implemented by the authorization module; declared here so every
 * module can enforce permissions without depending on it.
 *
 * <p>Project checks answer 404 NOT_FOUND when the user is not a member (or the project does not exist), so that
 * the existence of other projects is not disclosed, and 403 FORBIDDEN when the user is a member without the
 * permission.
 */
public interface ProjectAccess {
    /** Requires a PROJECT-scoped permission in the given project. */
    QaiPrincipal require(UUID projectId, Permission permission);

    /** Requires a GLOBAL permission (403 otherwise). */
    QaiPrincipal requireGlobal(Permission permission);

    /** Non-throwing check of a GLOBAL permission (no audit entry). */
    boolean hasGlobal(Permission permission);

    /** Effective permissions of the current user in the project (empty if not a member). */
    Set<Permission> permissionsIn(UUID projectId);

    /**
     * Projects the current user can see: every project for SUPER_ADMIN ({@link ProjectScope#all()}), otherwise
     * the projects the user is a member of. Use it to bound cross-project reads (dashboards).
     */
    ProjectScope readableProjects();

    /**
     * Non-throwing, non-auditing re-check for long-lived work that runs outside the request thread (e.g. event
     * streams): is this user (still) allowed this permission in the project? Reads current roles and membership.
     */
    boolean isAllowed(UUID userId, UUID projectId, Permission permission);

    /** Either every project ({@code all}) or an explicit set of project ids. */
    record ProjectScope(boolean all, Set<UUID> projectIds) {
        public ProjectScope {
            projectIds = Set.copyOf(projectIds);
        }

        public static ProjectScope everything() {
            return new ProjectScope(true, Set.of());
        }

        public static ProjectScope of(java.util.Collection<UUID> ids) {
            return new ProjectScope(false, Set.copyOf(ids));
        }

        public boolean includes(UUID projectId) {
            return all || projectIds.contains(projectId);
        }
    }
}
