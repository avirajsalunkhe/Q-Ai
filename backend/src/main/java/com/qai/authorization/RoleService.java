package com.qai.authorization;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.authorization.RoleViews.PermissionView;
import com.qai.authorization.RoleViews.RoleView;
import com.qai.authorization.domain.RbacRepository;
import com.qai.authorization.domain.RbacRepository.RoleRow;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.users.UserService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Role catalog administration and global role grants. Callers (controllers) check {@code role.manage} /
 * {@code user.manage} first.
 */
@Service
public class RoleService {

    private static final Pattern ROLE_CODE = Pattern.compile(
        "^[A-Z][A-Z0-9_]{2,63}$"
    );

    private final RbacRepository rbac;
    private final UserService users;
    private final AuditService audit;
    private final Clock clock;

    public RoleService(
        RbacRepository rbac,
        UserService users,
        AuditService audit,
        Clock clock
    ) {
        this.rbac = rbac;
        this.users = users;
        this.audit = audit;
        this.clock = clock;
    }

    public List<PermissionView> permissions() {
        return Arrays.stream(Permission.values())
            .map(p ->
                new PermissionView(p.code(), p.scope().name(), p.description())
            )
            .toList();
    }

    @Transactional(readOnly = true)
    public List<RoleView> list() {
        return rbac.listRoles().stream().map(this::view).toList();
    }

    @Transactional(readOnly = true)
    public RoleView get(String code) {
        return view(load(code));
    }

    /** Custom roles are PROJECT-scoped; global administration stays with SUPER_ADMIN. */
    @Transactional
    public RoleView createProjectRole(
        String code,
        String name,
        String description,
        Collection<String> permissions,
        UUID actor
    ) {
        if (!ROLE_CODE.matcher(code).matches()) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Role code must match " + ROLE_CODE.pattern()
            );
        }
        if (rbac.findRole(code).isPresent()) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Role " + code + " already exists"
            );
        }
        Set<String> codes = validateProjectPermissions(permissions);
        Instant now = now();
        UUID id = Ids.newId();
        rbac.insertRole(id, code, name, description, "PROJECT", false, now);
        rbac.replaceRolePermissions(id, codes, now);
        audit.record(
            Actor.user(actor),
            "role.create",
            "ROLE",
            code,
            null,
            Outcome.SUCCESS,
            Map.of("permissions", codes)
        );
        return get(code);
    }

    @Transactional
    public RoleView updatePermissions(
        String code,
        Collection<String> permissions,
        UUID actor
    ) {
        RoleRow role = load(code);
        if (
            DefaultRoles.SUPER_ADMIN.equals(role.code()) ||
            "GLOBAL".equals(role.scope())
        ) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Permissions of global roles cannot be changed"
            );
        }
        Set<String> codes = validateProjectPermissions(permissions);
        rbac.replaceRolePermissions(role.id(), codes, now());
        audit.record(
            Actor.user(actor),
            "role.update",
            "ROLE",
            code,
            null,
            Outcome.SUCCESS,
            Map.of("permissions", codes)
        );
        return get(code);
    }

    @Transactional
    public void delete(String code, UUID actor) {
        RoleRow role = load(code);
        if (role.system()) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Built-in roles cannot be deleted"
            );
        }
        if (rbac.countRoleUsage(role.id()) > 0) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Role is still assigned; reassign its members first"
            );
        }
        rbac.deleteRole(role.id());
        audit.record(
            Actor.user(actor),
            "role.delete",
            "ROLE",
            code,
            null,
            Outcome.SUCCESS,
            Map.of()
        );
    }

    @Transactional(readOnly = true)
    public Set<String> globalRolesOf(UUID userId) {
        if (!users.exists(userId)) {
            throw QaiException.notFound("User", userId);
        }
        return rbac.globalRoleCodes(userId);
    }

    /** Replaces the user's GLOBAL roles. The last active SUPER_ADMIN cannot lose the role. */
    @Transactional
    public Set<String> setGlobalRoles(
        UUID userId,
        Collection<String> roleCodes,
        UUID actor
    ) {
        if (!users.exists(userId)) {
            throw QaiException.notFound("User", userId);
        }
        Set<UUID> roleIds = new LinkedHashSet<>();
        Set<String> codes = new LinkedHashSet<>(roleCodes);
        for (String code : codes) {
            RoleRow role = load(code);
            if (!"GLOBAL".equals(role.scope())) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    code + " is a project role; assign it via project members"
                );
            }
            roleIds.add(role.id());
        }
        Set<String> current = rbac.globalRoleCodes(userId);
        if (
            current.contains(DefaultRoles.SUPER_ADMIN) &&
            !codes.contains(DefaultRoles.SUPER_ADMIN) &&
            rbac.countUsersWithGlobalRole(DefaultRoles.SUPER_ADMIN) <= 1
        ) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "The last super administrator cannot be removed"
            );
        }
        rbac.replaceGlobalRoles(userId, roleIds, actor, now());
        audit.record(
            Actor.user(actor),
            "user.global_roles",
            "USER",
            userId.toString(),
            null,
            Outcome.SUCCESS,
            Map.of("roles", codes)
        );
        return codes;
    }

    RoleRow load(String code) {
        return rbac
            .findRole(code)
            .orElseThrow(() -> QaiException.notFound("Role", code));
    }

    private static Set<String> validateProjectPermissions(
        Collection<String> permissions
    ) {
        Set<String> codes = new LinkedHashSet<>();
        for (String code : permissions) {
            Permission p = Permission.fromCode(code).orElseThrow(() ->
                new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Unknown permission " + code
                )
            );
            if (p.scope() != Permission.Scope.PROJECT) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    code + " is a global permission"
                );
            }
            codes.add(code);
        }
        return codes;
    }

    private RoleView view(RoleRow r) {
        List<String> perms = DefaultRoles.SUPER_ADMIN.equals(r.code())
            ? Arrays.stream(Permission.values()).map(Permission::code).toList()
            : rbac.rolePermissionCodes(r.id()).stream().sorted().toList();
        return new RoleView(
            r.id(),
            r.code(),
            r.name(),
            r.description(),
            r.scope(),
            r.system(),
            perms
        );
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
