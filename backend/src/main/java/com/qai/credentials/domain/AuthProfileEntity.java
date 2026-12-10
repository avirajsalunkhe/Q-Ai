package com.qai.credentials.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** How automated runs sign in to the application under test, in one environment, as one application role. */
@Entity
@Table(name = "auth_profiles")
public class AuthProfileEntity {

    @Id
    private UUID id;

    @Column(name = "project_id", nullable = false)
    private UUID projectId;

    @Column(name = "environment_id", nullable = false)
    private UUID environmentId;

    @Column(nullable = false, length = 200)
    private String name;

    @Column(nullable = false, length = 32)
    private String kind;

    @Column(name = "app_role", length = 100)
    private String appRole;

    @Column(name = "credential_id")
    private UUID credentialId;

    @Column(name = "login_url", length = 2048)
    private String loginUrl;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "settings")
    private Map<String, Object> settings;

    @Column(name = "requires_interaction", nullable = false)
    private boolean requiresInteraction;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private Long version;

    protected AuthProfileEntity() {}

    public AuthProfileEntity(
        UUID id,
        UUID projectId,
        UUID environmentId,
        String kind,
        Instant now
    ) {
        this.id = id;
        this.projectId = projectId;
        this.environmentId = environmentId;
        this.kind = kind;
        this.settings = new LinkedHashMap<>();
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setAppRole(String appRole) {
        this.appRole = appRole;
    }

    public void setCredentialId(UUID credentialId) {
        this.credentialId = credentialId;
    }

    public void setLoginUrl(String loginUrl) {
        this.loginUrl = loginUrl;
    }

    public void setSettings(Map<String, Object> settings) {
        this.settings = new LinkedHashMap<>(settings);
    }

    public void setRequiresInteraction(boolean requiresInteraction) {
        this.requiresInteraction = requiresInteraction;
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

    public UUID getEnvironmentId() {
        return environmentId;
    }

    public String getName() {
        return name;
    }

    public String getKind() {
        return kind;
    }

    public String getAppRole() {
        return appRole;
    }

    public UUID getCredentialId() {
        return credentialId;
    }

    public String getLoginUrl() {
        return loginUrl;
    }

    public Map<String, Object> getSettings() {
        return settings == null ? Map.of() : settings;
    }

    public boolean isRequiresInteraction() {
        return requiresInteraction;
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
