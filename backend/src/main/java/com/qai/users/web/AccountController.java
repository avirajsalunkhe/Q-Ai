package com.qai.users.web;

import com.qai.common.security.CurrentUser;
import com.qai.common.security.QaiPrincipal;
import com.qai.users.UserService;
import com.qai.users.UserViews.UserView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Account self-service. Activation and reset endpoints are public but require a single-use token; the
 * {@code /me} endpoints act on the signed-in user only.
 */
@RestController
@Tag(name = "Account")
public class AccountController {

    public record ActivateRequest(
        @NotBlank @Size(max = 64) String token,
        @NotBlank @Size(max = 128) String password
    ) {}

    public record ResetRequest(
        @NotBlank @Email @Size(max = 320) String email
    ) {}

    public record ResetConfirmRequest(
        @NotBlank @Size(max = 64) String token,
        @NotBlank @Size(max = 128) String newPassword
    ) {}

    public record ChangePasswordRequest(
        @NotBlank @Size(max = 128) String currentPassword,
        @NotBlank @Size(max = 128) String newPassword
    ) {}

    public record UpdateProfileRequest(
        @NotBlank @Size(max = 200) String displayName
    ) {}

    private final UserService users;

    public AccountController(UserService users) {
        this.users = users;
    }

    @PostMapping("/api/v1/auth/activate")
    @Operation(
        summary = "Activate an account with a one-time token and set its password"
    )
    public ResponseEntity<Void> activate(
        @Valid @RequestBody ActivateRequest request
    ) {
        users.activate(request.token(), request.password());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/auth/password-reset/request")
    @Operation(
        summary = "Request a password reset (always 202; no account enumeration)"
    )
    public ResponseEntity<Void> requestReset(
        @Valid @RequestBody ResetRequest request
    ) {
        users.requestPasswordReset(request.email());
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/api/v1/auth/password-reset/confirm")
    @Operation(
        summary = "Set a new password with a one-time reset token; ends all sessions"
    )
    public ResponseEntity<Void> confirmReset(
        @Valid @RequestBody ResetConfirmRequest request
    ) {
        users.resetPassword(request.token(), request.newPassword());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/api/v1/me")
    public UserView me() {
        return users.get(CurrentUser.require().userId());
    }

    @PatchMapping("/api/v1/me")
    public UserView updateMe(@Valid @RequestBody UpdateProfileRequest request) {
        QaiPrincipal me = CurrentUser.require();
        return users.rename(me.userId(), request.displayName(), me.userId());
    }

    @PutMapping("/api/v1/me/password")
    @Operation(summary = "Change own password; other sessions are ended")
    public ResponseEntity<Void> changePassword(
        @Valid @RequestBody ChangePasswordRequest request
    ) {
        QaiPrincipal me = CurrentUser.require();
        users.changePassword(
            me.userId(),
            me.sessionId(),
            request.currentPassword(),
            request.newPassword()
        );
        return ResponseEntity.noContent().build();
    }
}
