package com.qai.artifacts.storage;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param backend storage implementation: {@code local} (Phase 1). {@code s3} is reserved for a later phase.
 * @param root root directory for the local backend (env QAI_STORAGE_ROOT); must be outside source control
 * @param repositoriesRoot optional root of the published test repositories, one directory per project (env
 *     QAI_REPOSITORIES_ROOT, e.g. workspace/projects); blank keeps them under {@code root}
 * @param temporaryRoot optional root of generation runs' temporary trees, one directory per run (env
 *     QAI_TEMPORARY_ROOT, e.g. workspace/temporary); blank keeps them under {@code root}
 */
@Validated
@ConfigurationProperties(prefix = "qai.storage")
public record StorageProperties(
    @NotBlank @Pattern(regexp = "local") String backend,
    @NotBlank String root,
    String repositoriesRoot,
    String temporaryRoot
) {}
