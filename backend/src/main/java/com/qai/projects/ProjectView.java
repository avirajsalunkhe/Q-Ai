package com.qai.projects;

import com.qai.projects.ProjectPolicies.ExecutionPolicy;
import com.qai.projects.ProjectPolicies.GenerationPolicy;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** contract: project.schema.json (v1, additive Phase 2 fields). */
public record ProjectView(
    UUID id,
    String key,
    String name,
    String description,
    String status,
    String applicationName,
    String applicationDescription,
    List<String> allowedDomains,
    ExecutionPolicy executionPolicy,
    GenerationPolicy generationPolicy,
    int artifactRetentionDays,
    Long aiMonthlyTokenLimit,
    BigDecimal aiMonthlyCostLimitUsd,
    Instant archivedAt,
    Instant createdAt,
    Instant updatedAt,
    long version
) {}
