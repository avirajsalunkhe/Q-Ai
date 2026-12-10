package com.qai.projects.domain;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.projects.ProjectPolicies.ExecutionPolicy;
import com.qai.projects.ProjectPolicies.GenerationPolicy;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "projects")
public class ProjectEntity {

    public static final String ACTIVE = "ACTIVE";
    public static final String ARCHIVED = "ARCHIVED";

    @Id
    private UUID id;

    @Column(name = "project_key", nullable = false, length = 63)
    private String key;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(columnDefinition = "text")
    private String description;

    @Column(name = "application_name", length = 200)
    private String applicationName;

    @Column(name = "application_description", columnDefinition = "text")
    private String applicationDescription;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "allowed_domains")
    private List<String> allowedDomains;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "execution_policy")
    private ExecutionPolicy executionPolicy;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "generation_policy")
    private GenerationPolicy generationPolicy;

    @Column(name = "artifact_retention_days", nullable = false)
    private int artifactRetentionDays;

    @Column(name = "ai_monthly_token_limit")
    private Long aiMonthlyTokenLimit;

    @Column(name = "ai_monthly_cost_limit_usd", precision = 12, scale = 2)
    private BigDecimal aiMonthlyCostLimitUsd;

    @Column(nullable = false, length = 16)
    private String status;

    @Column(name = "archived_at")
    private Instant archivedAt;

    @Column(name = "created_by")
    private UUID createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private Long version;

    protected ProjectEntity() {}

    public static ProjectEntity create(
        UUID id,
        String key,
        String name,
        String description,
        UUID createdBy,
        Instant now
    ) {
        ProjectEntity p = new ProjectEntity();
        p.id = id;
        p.key = key;
        p.name = name;
        p.description = description;
        p.allowedDomains = new ArrayList<>();
        p.executionPolicy = ExecutionPolicy.DEFAULT;
        p.generationPolicy = GenerationPolicy.DEFAULT;
        p.artifactRetentionDays = 30;
        p.status = ACTIVE;
        p.createdBy = createdBy;
        p.createdAt = now;
        p.updatedAt = now;
        return p;
    }

    public void requireActive() {
        if (!ACTIVE.equals(status)) {
            throw new QaiException(
                ErrorCode.PROJECT_ARCHIVED,
                "Project is archived; restore it to make changes"
            );
        }
    }

    public void archive(Instant now) {
        requireActive();
        status = ARCHIVED;
        archivedAt = now;
        updatedAt = now;
    }

    public void restore(Instant now) {
        if (!ARCHIVED.equals(status)) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Project is not archived"
            );
        }
        status = ACTIVE;
        archivedAt = null;
        updatedAt = now;
    }

    public void touch(Instant now) {
        updatedAt = now;
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public void setApplicationName(String applicationName) {
        this.applicationName = applicationName;
    }

    public void setApplicationDescription(String applicationDescription) {
        this.applicationDescription = applicationDescription;
    }

    public void setAllowedDomains(List<String> allowedDomains) {
        this.allowedDomains = new ArrayList<>(allowedDomains);
    }

    public void setExecutionPolicy(ExecutionPolicy executionPolicy) {
        this.executionPolicy = executionPolicy;
    }

    public void setGenerationPolicy(GenerationPolicy generationPolicy) {
        this.generationPolicy = generationPolicy;
    }

    public void setArtifactRetentionDays(int artifactRetentionDays) {
        this.artifactRetentionDays = artifactRetentionDays;
    }

    public void setAiMonthlyTokenLimit(Long aiMonthlyTokenLimit) {
        this.aiMonthlyTokenLimit = aiMonthlyTokenLimit;
    }

    public void setAiMonthlyCostLimitUsd(BigDecimal aiMonthlyCostLimitUsd) {
        this.aiMonthlyCostLimitUsd = aiMonthlyCostLimitUsd;
    }

    public UUID getId() {
        return id;
    }

    public String getKey() {
        return key;
    }

    public String getName() {
        return name;
    }

    public String getDescription() {
        return description;
    }

    public String getApplicationName() {
        return applicationName;
    }

    public String getApplicationDescription() {
        return applicationDescription;
    }

    public List<String> getAllowedDomains() {
        return allowedDomains == null ? List.of() : List.copyOf(allowedDomains);
    }

    public ExecutionPolicy getExecutionPolicy() {
        return (
            executionPolicy == null ? ExecutionPolicy.DEFAULT : executionPolicy
        ).withDefaults();
    }

    public GenerationPolicy getGenerationPolicy() {
        return (
            generationPolicy == null
                ? GenerationPolicy.DEFAULT
                : generationPolicy
        ).withDefaults();
    }

    public int getArtifactRetentionDays() {
        return artifactRetentionDays;
    }

    public Long getAiMonthlyTokenLimit() {
        return aiMonthlyTokenLimit;
    }

    public BigDecimal getAiMonthlyCostLimitUsd() {
        return aiMonthlyCostLimitUsd;
    }

    public String getStatus() {
        return status;
    }

    public Instant getArchivedAt() {
        return archivedAt;
    }

    public UUID getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Long getVersion() {
        return version;
    }
}
