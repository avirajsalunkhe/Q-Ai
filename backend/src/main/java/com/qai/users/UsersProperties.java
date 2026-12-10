package com.qai.users;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param publicBaseUrl base URL of the web UI, used to build activation / password-reset links
 */
@Validated
@ConfigurationProperties("qai.users")
public record UsersProperties(
    @NotBlank String publicBaseUrl,
    @NotNull Duration activationTtl,
    @NotNull Duration passwordResetTtl,
    @Min(12) @Max(128) int passwordMinLength
) {}
