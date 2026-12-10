package com.qai.artifacts.storage;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param backend storage implementation: {@code local} (Phase 1). {@code s3} is reserved for a later phase.
 * @param root root directory for the local backend (env QAI_STORAGE_ROOT); must be outside source control
 */
@Validated
@ConfigurationProperties(prefix = "qai.storage")
public record StorageProperties(
    @NotBlank @Pattern(regexp = "local") String backend,
    @NotBlank String root
) {}
