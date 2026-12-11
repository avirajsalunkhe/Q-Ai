package com.qai.artifacts.storage;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * @param backend storage implementation: {@code local} (default) or {@code s3} (objects in an S3-compatible bucket,
 *     trees still under {@code root}; see {@code S3StorageService})
 * @param root root directory for the local backend (env QAI_STORAGE_ROOT); must be outside source control
 * @param repositoriesRoot optional root of the published test repositories, one directory per project (env
 *     QAI_REPOSITORIES_ROOT, e.g. workspace/projects); blank keeps them under {@code root}
 * @param temporaryRoot optional root of generation runs' temporary trees, one directory per run (env
 *     QAI_TEMPORARY_ROOT, e.g. workspace/temporary); blank keeps them under {@code root}
 */
@Validated
@ConfigurationProperties(prefix = "qai.storage")
public record StorageProperties(
    @NotBlank @Pattern(regexp = "local|s3") String backend,
    @NotBlank String root,
    String repositoriesRoot,
    String temporaryRoot
) {}
