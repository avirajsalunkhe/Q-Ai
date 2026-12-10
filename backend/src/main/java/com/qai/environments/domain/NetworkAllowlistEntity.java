package com.qai.environments.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;

/** An administrator-approved private destination: a CIDR block or a host name pattern. */
@Entity
@Table(name = "network_allowlist")
public class NetworkAllowlistEntity {

    public static final String CIDR = "CIDR";
    public static final String HOST = "HOST";

    @Id
    private UUID id;

    @Column(nullable = false, length = 8)
    private String kind;

    @Column(nullable = false, length = 255)
    private String value;

    @Column(length = 500)
    private String description;

    @Column(name = "approved_by")
    private UUID approvedBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected NetworkAllowlistEntity() {}

    public NetworkAllowlistEntity(
        UUID id,
        String kind,
        String value,
        String description,
        UUID approvedBy,
        Instant createdAt
    ) {
        this.id = id;
        this.kind = kind;
        this.value = value;
        this.description = description;
        this.approvedBy = approvedBy;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public String getKind() {
        return kind;
    }

    public String getValue() {
        return value;
    }

    public String getDescription() {
        return description;
    }

    public UUID getApprovedBy() {
        return approvedBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
