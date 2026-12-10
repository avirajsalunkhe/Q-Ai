package com.qai.projects.web;

import com.qai.authorization.MembershipService;
import com.qai.authorization.RoleViews.MemberView;
import com.qai.common.security.CurrentUser;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.web.PageResponse;
import com.qai.projects.ProjectPolicies.ExecutionPolicy;
import com.qai.projects.ProjectPolicies.GenerationPolicy;
import com.qai.projects.ProjectService;
import com.qai.projects.ProjectService.ProjectUpdate;
import com.qai.projects.ProjectView;
import com.qai.users.UserViews.UserView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Projects and their members. Every project-scoped call checks membership + permission first. */
@RestController
@RequestMapping("/api/v1/projects")
@Tag(name = "Projects")
@SecurityRequirement(name = "bearer")
public class ProjectController {

    public record CreateProjectRequest(
        @NotBlank @Size(max = 63) String key,
        @NotBlank @Size(max = 200) String name,
        @Size(max = 4000) String description
    ) {}

    public record UpdateProjectRequest(
        @Size(max = 200) String name,
        @Size(max = 4000) String description,
        @Size(max = 200) String applicationName,
        @Size(max = 10000) String applicationDescription,
        @Size(max = 50) List<@NotBlank @Size(max = 253) String> allowedDomains,
        @Valid ExecutionPolicy executionPolicy,
        @Valid GenerationPolicy generationPolicy,
        @Min(1) @Max(3650) Integer artifactRetentionDays,
        @Min(-1) Long aiMonthlyTokenLimit,
        @DecimalMin("-1") BigDecimal aiMonthlyCostLimitUsd
    ) {}

    public record PutMemberRequest(@NotBlank @Size(max = 64) String role) {}

    public record MemberResponse(
        UUID userId,
        String email,
        String displayName,
        String status,
        String role,
        java.time.Instant addedAt
    ) {}

    public record MyPermissions(UUID projectId, List<String> permissions) {}

    private final ProjectService projects;
    private final MembershipService memberships;
    private final ProjectAccess access;

    public ProjectController(
        ProjectService projects,
        MembershipService memberships,
        ProjectAccess access
    ) {
        this.projects = projects;
        this.memberships = memberships;
        this.access = access;
    }

    @GetMapping
    @Operation(summary = "Projects the signed-in user is a member of")
    public PageResponse<ProjectView> list(
        @RequestParam(defaultValue = "false") boolean includeArchived,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return projects.listFor(
            CurrentUser.require(),
            includeArchived,
            page,
            size
        );
    }

    @PostMapping
    public ResponseEntity<ProjectView> create(
        @Valid @RequestBody CreateProjectRequest request
    ) {
        QaiPrincipal me = access.requireGlobal(Permission.PROJECT_CREATE);
        ProjectView created = projects.create(
            request.key(),
            request.name(),
            request.description(),
            me.userId()
        );
        return ResponseEntity.created(
            URI.create("/api/v1/projects/" + created.id())
        ).body(created);
    }

    @GetMapping("/{projectId}")
    public ProjectView get(@PathVariable UUID projectId) {
        access.require(projectId, Permission.PROJECT_READ);
        return projects.get(projectId);
    }

    @PatchMapping("/{projectId}")
    @Operation(
        summary = "Change project settings and policies. AI limits: send -1 to remove a limit."
    )
    public ProjectView update(
        @PathVariable UUID projectId,
        @Valid @RequestBody UpdateProjectRequest r
    ) {
        QaiPrincipal me = access.require(projectId, Permission.PROJECT_UPDATE);
        return projects.update(
            projectId,
            new ProjectUpdate(
                r.name(),
                r.description(),
                r.applicationName(),
                r.applicationDescription(),
                r.allowedDomains(),
                r.executionPolicy(),
                r.generationPolicy(),
                r.artifactRetentionDays(),
                r.aiMonthlyTokenLimit(),
                r.aiMonthlyCostLimitUsd()
            ),
            me.userId()
        );
    }

    @PostMapping("/{projectId}/archive")
    public ProjectView archive(@PathVariable UUID projectId) {
        QaiPrincipal me = access.require(projectId, Permission.PROJECT_ARCHIVE);
        return projects.archive(projectId, me.userId());
    }

    @PostMapping("/{projectId}/restore")
    public ProjectView restore(@PathVariable UUID projectId) {
        QaiPrincipal me = access.require(projectId, Permission.PROJECT_ARCHIVE);
        return projects.restore(projectId, me.userId());
    }

    @GetMapping("/{projectId}/my-permissions")
    @Operation(
        summary = "The signed-in user's permissions in the project (navigation only; enforced server-side)"
    )
    public MyPermissions myPermissions(@PathVariable UUID projectId) {
        access.require(projectId, Permission.PROJECT_READ);
        return new MyPermissions(
            projectId,
            access
                .permissionsIn(projectId)
                .stream()
                .filter(p -> p.scope() == Permission.Scope.PROJECT)
                .map(Permission::code)
                .sorted()
                .toList()
        );
    }

    @GetMapping("/{projectId}/members")
    public List<MemberResponse> members(@PathVariable UUID projectId) {
        access.require(projectId, Permission.MEMBER_READ);
        List<MemberView> members = memberships.list(projectId);
        Map<UUID, UserView> users = memberships.usersOf(members);
        return members
            .stream()
            .map(m -> member(m, users.get(m.userId())))
            .toList();
    }

    @PutMapping("/{projectId}/members/{userId}")
    @Operation(summary = "Add a member or change their project role")
    public MemberResponse putMember(
        @PathVariable UUID projectId,
        @PathVariable UUID userId,
        @Valid @RequestBody PutMemberRequest request
    ) {
        QaiPrincipal me = access.require(projectId, Permission.MEMBER_MANAGE);
        projects.requireActive(projectId);
        MemberView m = memberships.put(
            projectId,
            userId,
            request.role(),
            me.userId()
        );
        return member(m, memberships.usersOf(List.of(m)).get(userId));
    }

    @DeleteMapping("/{projectId}/members/{userId}")
    public ResponseEntity<Void> removeMember(
        @PathVariable UUID projectId,
        @PathVariable UUID userId
    ) {
        QaiPrincipal me = access.require(projectId, Permission.MEMBER_MANAGE);
        projects.requireActive(projectId);
        memberships.remove(projectId, userId, me.userId());
        return ResponseEntity.noContent().build();
    }

    private static MemberResponse member(MemberView m, UserView u) {
        return new MemberResponse(
            m.userId(),
            u == null ? null : u.email(),
            u == null ? null : u.displayName(),
            u == null ? null : u.status(),
            m.role(),
            m.addedAt()
        );
    }
}
