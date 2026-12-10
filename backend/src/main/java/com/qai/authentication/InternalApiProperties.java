package com.qai.authentication;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Shared secret for /internal/** service calls (env QAI_INTERNAL_TOKEN). Startup fails if it is missing or
 * shorter than 32 characters. The value is never logged.
 */
@Validated
@ConfigurationProperties(prefix = "qai.security.internal")
public record InternalApiProperties(
    @NotBlank @Size(min = 32, max = 512) String token
) {
    @Override
    public String toString() {
        return "InternalApiProperties[token=****]";
    }
}
