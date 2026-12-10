package com.qai.authorization;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.authorization.RoleViews.MemberView;
import com.qai.authorization.domain.RbacRepository;
import com.qai.authorization.domain.RbacRepository.RoleRow;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.users.UserService;
import com.qai.users.UserViews.UserView;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Project membership (table project_members). Callers check member.manage / member.read first. */
@Service
public class MembershipService {

    private final RbacRepository rbac;
    private final RoleService roles;
    private final UserService users;
    private final AuditService audit;
    private final Clock clock;

    public MembershipService(
        RbacRepository rbac,
        RoleService roles,
        UserService users,
        AuditService audit,
        Clock clock
    ) {
        this.rbac = rbac;
        this.roles = roles;
        this.users = users;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<MemberView> list(UUID projectId) {
        return rbac
            .listMembers(projectId)
            .stream()
            .map(m -> new MemberView(m.userId(), m.roleCode(), m.addedAt()))
            .toList();
    }

    /** Users of the given members, in one query. */
    @Transactional(readOnly = true)
    public Map<UUID, UserView> usersOf(List<MemberView> members) {
        return users.getAll(members.stream().map(MemberView::userId).toList());
    }

    /** Adds or changes a member. Joins the caller's transaction (project creation adds its first admin). */
    @Transactional(propagation = Propagation.REQUIRED)
    public MemberView put(
        UUID projectId,
        UUID userId,
        String roleCode,
        UUID actor
    ) {
        RoleRow role = roles.load(roleCode);
        if (!"PROJECT".equals(role.scope())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                roleCode + " is not a project role"
            );
        }
        if (!users.exists(userId)) {
            throw QaiException.notFound("User", userId);
        }
        rbac.findMember(projectId, userId)
            .filter(
                m ->
                    DefaultRoles.PROJECT_ADMIN.equals(m.roleCode()) &&
                    !DefaultRoles.PROJECT_ADMIN.equals(roleCode)
            )
            .ifPresent(m -> requireAnotherAdmin(projectId));
        rbac.upsertMember(
            projectId,
            userId,
            role.id(),
            actor,
            clock.instant().truncatedTo(ChronoUnit.MICROS)
        );
        audit.record(
            Actor.user(actor),
            "project.member_put",
            "USER",
            userId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("role", roleCode)
        );
        return rbac
            .findMember(projectId, userId)
            .map(m -> new MemberView(m.userId(), m.roleCode(), m.addedAt()))
            .orElseThrow();
    }

    @Transactional
    public void remove(UUID projectId, UUID userId, UUID actor) {
        var member = rbac
            .findMember(projectId, userId)
            .orElseThrow(() -> QaiException.notFound("Member", userId));
        if (DefaultRoles.PROJECT_ADMIN.equals(member.roleCode())) {
            requireAnotherAdmin(projectId);
        }
        rbac.removeMember(projectId, userId);
        audit.record(
            Actor.user(actor),
            "project.member_remove",
            "USER",
            userId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
    }

    @Transactional(readOnly = true)
    public List<UUID> projectIdsOf(UUID userId) {
        return rbac.projectIdsOf(userId);
    }

    private void requireAnotherAdmin(UUID projectId) {
        if (
            rbac.countMembersWithRoleForUpdate(
                projectId,
                DefaultRoles.PROJECT_ADMIN
            ) <= 1
        ) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "A project needs at least one PROJECT_ADMIN"
            );
        }
    }
}
