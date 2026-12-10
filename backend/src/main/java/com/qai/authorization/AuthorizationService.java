package com.qai.authorization;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.authorization.domain.RbacRepository;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.CurrentUser;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Backend enforcement of RBAC. Every user-facing endpoint calls {@link #require} (project-scoped) or
 * {@link #requireGlobal} before touching data. SUPER_ADMIN holds every permission in every project.
 */
@Service
public class AuthorizationService implements ProjectAccess {

    private static final Logger log = LoggerFactory.getLogger(
        AuthorizationService.class
    );

    private final RbacRepository rbac;
    private final AuditService audit;

    public AuthorizationService(RbacRepository rbac, AuditService audit) {
        this.rbac = rbac;
        this.audit = audit;
    }

    /** Denials are audited in their own transaction (the request fails afterwards). */
    private void auditDenied(
        QaiPrincipal principal,
        UUID projectId,
        Permission permission,
        String reason
    ) {
        audit.recordIndependently(
            Actor.user(principal.userId()),
            "access.denied",
            projectId == null ? "PERMISSION" : "PROJECT",
            projectId == null ? permission.code() : projectId.toString(),
            projectId,
            Outcome.DENIED,
            Map.of("permission", permission.code(), "reason", reason)
        );
    }

    @Override
    @Transactional(readOnly = true)
    public QaiPrincipal require(UUID projectId, Permission permission) {
        if (permission.scope() != Permission.Scope.PROJECT) {
            throw new IllegalArgumentException(
                permission + " is not a project permission"
            );
        }
        QaiPrincipal principal = CurrentUser.require();
        if (principal.isSuperAdmin()) {
            return principal;
        }
        Optional<Set<String>> codes = rbac.memberPermissionCodes(
            projectId,
            principal.userId()
        );
        if (codes.isEmpty()) {
            // Do not reveal whether the project exists.
            log.info(
                "Project access denied (not a member): user={} project={}",
                principal.userId(),
                projectId
            );
            auditDenied(principal, projectId, permission, "not_member");
            throw QaiException.notFound("Project", projectId);
        }
        if (!codes.get().contains(permission.code())) {
            log.info(
                "Permission denied: user={} project={} permission={}",
                principal.userId(),
                projectId,
                permission.code()
            );
            auditDenied(principal, projectId, permission, "missing_permission");
            throw new QaiException(
                ErrorCode.FORBIDDEN,
                "Missing permission " + permission.code()
            );
        }
        return principal;
    }

    @Override
    @Transactional(readOnly = true)
    public QaiPrincipal requireGlobal(Permission permission) {
        QaiPrincipal principal = CurrentUser.require();
        if (principal.isSuperAdmin()) {
            return principal;
        }
        if (
            !rbac
                .globalPermissionCodes(principal.userId())
                .contains(permission.code())
        ) {
            log.info(
                "Global permission denied: user={} permission={}",
                principal.userId(),
                permission.code()
            );
            auditDenied(principal, null, permission, "missing_permission");
            throw new QaiException(
                ErrorCode.FORBIDDEN,
                "Missing permission " + permission.code()
            );
        }
        return principal;
    }

    @Override
    @Transactional(readOnly = true)
    public Set<Permission> permissionsIn(UUID projectId) {
        QaiPrincipal principal = CurrentUser.require();
        if (principal.isSuperAdmin()) {
            return EnumSet.allOf(Permission.class);
        }
        Set<Permission> result = EnumSet.noneOf(Permission.class);
        rbac.memberPermissionCodes(projectId, principal.userId()).ifPresent(
            codes ->
                codes.forEach(c ->
                    Permission.fromCode(c).ifPresent(result::add)
                )
        );
        return result;
    }

    @Override
    @Transactional(readOnly = true)
    public boolean hasGlobal(Permission permission) {
        QaiPrincipal principal = CurrentUser.require();
        return (
            principal.isSuperAdmin() ||
            rbac
                .globalPermissionCodes(principal.userId())
                .contains(permission.code())
        );
    }

    @Override
    @Transactional(readOnly = true)
    public ProjectScope readableProjects() {
        QaiPrincipal principal = CurrentUser.require();
        if (principal.isSuperAdmin()) {
            return ProjectScope.everything();
        }
        return ProjectScope.of(rbac.projectIdsOf(principal.userId()));
    }

    @Override
    @Transactional(readOnly = true)
    public boolean isAllowed(
        UUID userId,
        UUID projectId,
        Permission permission
    ) {
        if (rbac.globalRoleCodes(userId).contains(DefaultRoles.SUPER_ADMIN)) {
            return true;
        }
        if (permission.scope() == Permission.Scope.GLOBAL) {
            return rbac
                .globalPermissionCodes(userId)
                .contains(permission.code());
        }
        return rbac
            .memberPermissionCodes(projectId, userId)
            .map(codes -> codes.contains(permission.code()))
            .orElse(false);
    }

    /** Global permissions of the current user (for navigation). */
    @Transactional(readOnly = true)
    public Set<Permission> globalPermissions() {
        QaiPrincipal principal = CurrentUser.require();
        if (principal.isSuperAdmin()) {
            return EnumSet.allOf(Permission.class);
        }
        Set<Permission> result = EnumSet.noneOf(Permission.class);
        rbac.globalPermissionCodes(principal.userId()).forEach(c ->
            Permission.fromCode(c).ifPresent(result::add)
        );
        return result;
    }

    /** Global role codes of a user; used when building the principal. */
    @Transactional(readOnly = true)
    public Set<String> globalRoles(UUID userId) {
        return rbac.globalRoleCodes(userId);
    }
}
