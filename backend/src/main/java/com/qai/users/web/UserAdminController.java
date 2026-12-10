package com.qai.users.web;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.web.PageResponse;
import com.qai.users.UserService;
import com.qai.users.UserViews.CreatedUser;
import com.qai.users.UserViews.OneTimeLink;
import com.qai.users.UserViews.UserView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Platform user administration (global permission user.manage). */
@RestController
@RequestMapping("/api/v1/users")
@Tag(name = "Users")
@SecurityRequirement(name = "bearer")
public class UserAdminController {

    public record CreateUserRequest(
        @NotBlank @Email @Size(max = 320) String email,
        @NotBlank @Size(max = 200) String displayName
    ) {}

    public record UpdateUserRequest(
        @NotBlank @Size(max = 200) String displayName
    ) {}

    private final UserService users;
    private final ProjectAccess access;

    public UserAdminController(UserService users, ProjectAccess access) {
        this.users = users;
        this.access = access;
    }

    @GetMapping
    @Operation(summary = "List users")
    public PageResponse<UserView> list(
        @RequestParam(required = false) @Size(max = 200) String q,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        access.requireGlobal(Permission.USER_MANAGE);
        return users.list(q, page, size);
    }

    @PostMapping
    @Operation(
        summary = "Create a pending user; returns a one-time activation link (shown once)"
    )
    public ResponseEntity<CreatedUser> create(
        @Valid @RequestBody CreateUserRequest request
    ) {
        QaiPrincipal admin = access.requireGlobal(Permission.USER_MANAGE);
        CreatedUser created = users.create(
            request.email(),
            request.displayName(),
            admin.userId()
        );
        return ResponseEntity.created(
            URI.create("/api/v1/users/" + created.user().id())
        ).body(created);
    }

    @GetMapping("/{userId}")
    public UserView get(@PathVariable UUID userId) {
        access.requireGlobal(Permission.USER_MANAGE);
        return users.get(userId);
    }

    @PatchMapping("/{userId}")
    public UserView update(
        @PathVariable UUID userId,
        @Valid @RequestBody UpdateUserRequest request
    ) {
        QaiPrincipal admin = access.requireGlobal(Permission.USER_MANAGE);
        return users.rename(userId, request.displayName(), admin.userId());
    }

    @PostMapping("/{userId}/deactivate")
    @Operation(
        summary = "Disable the account and end all its sessions immediately"
    )
    public UserView deactivate(@PathVariable UUID userId) {
        QaiPrincipal admin = access.requireGlobal(Permission.USER_MANAGE);
        return users.deactivate(userId, admin.userId());
    }

    @PostMapping("/{userId}/reactivate")
    public UserView reactivate(@PathVariable UUID userId) {
        QaiPrincipal admin = access.requireGlobal(Permission.USER_MANAGE);
        return users.reactivate(userId, admin.userId());
    }

    @PostMapping("/{userId}/password-reset-link")
    @Operation(
        summary = "Issue a one-time password reset (or activation) link, shown once"
    )
    public OneTimeLink resetLink(@PathVariable UUID userId) {
        QaiPrincipal admin = access.requireGlobal(Permission.USER_MANAGE);
        return users.issuePasswordResetLink(userId, admin.userId());
    }
}
