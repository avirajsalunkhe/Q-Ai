package com.qai.environments.domain;

import com.qai.environments.EnvironmentViews.ExecutionRestrictions;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "environments")
public class EnvironmentEntity {

    public static final String PROD = "PROD";

    @Id
    private UUID id;

    @Column(name = "project_id", nullable = false)
    private UUID projectId;

    @Column(name = "env_key", nullable = false, length = 63)
    private String key;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(nullable = false, length = 16)
    private String kind;

    @Column(name = "base_url", nullable = false, length = 2048)
    private String baseUrl;

    @Column(name = "api_base_url", length = 2048)
    private String apiBaseUrl;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "allowed_origins")
    private List<String> allowedOrigins;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "variables")
    private Map<String, String> variables;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "execution_restrictions")
    private ExecutionRestrictions executionRestrictions;

    @Column(name = "allow_mutation", nullable = false)
    private boolean allowMutation;

    @Column(name = "is_default", nullable = false)
    private boolean isDefault;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private Long version;

    protected EnvironmentEntity() {}

    public EnvironmentEntity(UUID id, UUID projectId, String key, Instant now) {
        this.id = id;
        this.projectId = projectId;
        this.key = key;
        this.allowedOrigins = List.of();
        this.variables = new LinkedHashMap<>();
        this.executionRestrictions = ExecutionRestrictions.NONE;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public boolean isProduction() {
        return PROD.equals(kind);
    }

    public void setName(String name) {
        this.name = name;
    }

    /** Changing the kind to PROD always turns mutation testing off; it must be re-approved explicitly. */
    public void setKind(String kind) {
        if (PROD.equals(kind) && !PROD.equals(this.kind)) {
            this.allowMutation = false;
        }
        this.kind = kind;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public void setApiBaseUrl(String apiBaseUrl) {
        this.apiBaseUrl = apiBaseUrl;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins = List.copyOf(allowedOrigins);
    }

    public void setVariables(Map<String, String> variables) {
        this.variables = new LinkedHashMap<>(variables);
    }

    public void setExecutionRestrictions(
        ExecutionRestrictions executionRestrictions
    ) {
        this.executionRestrictions = executionRestrictions;
    }

    public void setAllowMutation(boolean allowMutation) {
        this.allowMutation = allowMutation;
    }

    public void setDefault(boolean isDefault) {
        this.isDefault = isDefault;
    }

    public void touch(Instant now) {
        this.updatedAt = now;
    }

    public UUID getId() {
        return id;
    }

    public UUID getProjectId() {
        return projectId;
    }

    public String getKey() {
        return key;
    }

    public String getName() {
        return name;
    }

    public String getKind() {
        return kind;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getApiBaseUrl() {
        return apiBaseUrl;
    }

    public List<String> getAllowedOrigins() {
        return allowedOrigins == null ? List.of() : allowedOrigins;
    }

    public Map<String, String> getVariables() {
        return variables == null ? Map.of() : variables;
    }

    public ExecutionRestrictions getExecutionRestrictions() {
        return executionRestrictions == null
            ? ExecutionRestrictions.NONE
            : executionRestrictions;
    }

    public boolean isAllowMutation() {
        return allowMutation;
    }

    public boolean isDefault() {
        return isDefault;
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
