package com.qai.authorization.web;

import com.qai.authorization.AuthorizationService;
import com.qai.authorization.RoleService;
import com.qai.authorization.RoleViews.PermissionView;
import com.qai.authorization.RoleViews.RoleView;
import com.qai.common.security.Permission;
import com.qai.common.security.QaiPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Roles")
@SecurityRequirement(name = "bearer")
public class RoleController {

    public record CreateRoleRequest(
        @NotBlank @Size(max = 64) String code,
        @NotBlank @Size(max = 200) String name,
        @Size(max = 1000) String description,
        @NotNull @Size(max = 100) List<@NotBlank String> permissions
    ) {}

    public record RolePermissionsRequest(
        @NotNull @Size(max = 100) List<@NotBlank String> permissions
    ) {}

    public record GlobalRolesRequest(
        @NotNull @Size(max = 20) List<@NotBlank String> roles
    ) {}

    public record GlobalRolesResponse(UUID userId, Set<String> roles) {}

    public record MyGlobalPermissions(
        Set<String> roles,
        List<String> permissions
    ) {}

    private final RoleService roles;
    private final AuthorizationService authz;

    public RoleController(RoleService roles, AuthorizationService authz) {
        this.roles = roles;
        this.authz = authz;
    }

    @GetMapping("/api/v1/permissions")
    @Operation(summary = "Permission catalog")
    public List<PermissionView> permissions() {
        authz.requireGlobal(Permission.ROLE_MANAGE);
        return roles.permissions();
    }

    @GetMapping("/api/v1/roles")
    @Operation(
        summary = "List roles (any signed-in user; needed to assign project members)"
    )
    public List<RoleView> list() {
        return roles.list();
    }

    @PostMapping("/api/v1/roles")
    public ResponseEntity<RoleView> create(
        @Valid @RequestBody CreateRoleRequest request
    ) {
        QaiPrincipal admin = authz.requireGlobal(Permission.ROLE_MANAGE);
        RoleView role = roles.createProjectRole(
            request.code(),
            request.name(),
            request.description(),
            request.permissions(),
            admin.userId()
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(role);
    }

    @PutMapping("/api/v1/roles/{code}/permissions")
    public RoleView updatePermissions(
        @PathVariable String code,
        @Valid @RequestBody RolePermissionsRequest request
    ) {
        QaiPrincipal admin = authz.requireGlobal(Permission.ROLE_MANAGE);
        return roles.updatePermissions(
            code,
            request.permissions(),
            admin.userId()
        );
    }

    @DeleteMapping("/api/v1/roles/{code}")
    public ResponseEntity<Void> delete(@PathVariable String code) {
        QaiPrincipal admin = authz.requireGlobal(Permission.ROLE_MANAGE);
        roles.delete(code, admin.userId());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/users/{userId}/global-roles")
    public GlobalRolesResponse globalRoles(@PathVariable UUID userId) {
        authz.requireGlobal(Permission.USER_MANAGE);
        return new GlobalRolesResponse(userId, roles.globalRolesOf(userId));
    }

    @PutMapping("/api/v1/users/{userId}/global-roles")
    public GlobalRolesResponse setGlobalRoles(
        @PathVariable UUID userId,
        @Valid @RequestBody GlobalRolesRequest request
    ) {
        QaiPrincipal admin = authz.requireGlobal(Permission.ROLE_MANAGE);
        return new GlobalRolesResponse(
            userId,
            roles.setGlobalRoles(userId, request.roles(), admin.userId())
        );
    }

    @GetMapping("/api/v1/me/permissions")
    @Operation(
        summary = "Global roles and permissions of the signed-in user (for navigation only; enforced server-side)"
    )
    public MyGlobalPermissions myPermissions() {
        QaiPrincipal me = com.qai.common.security.CurrentUser.require();
        return new MyGlobalPermissions(
            me.globalRoles(),
            authz
                .globalPermissions()
                .stream()
                .filter(p -> p.scope() == Permission.Scope.GLOBAL)
                .map(Permission::code)
                .sorted()
                .toList()
        );
    }
}
