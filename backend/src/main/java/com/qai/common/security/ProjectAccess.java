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
}
