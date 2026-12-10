package com.qai.artifacts.storage;

import java.util.Objects;
import java.util.UUID;

/** Fully-qualified storage location. Project isolation is structural: every location belongs to one project. */
public record StorageLocation(
    UUID projectId,
    StorageArea area,
    StorageKey key
) {
    public StorageLocation {
        Objects.requireNonNull(projectId, "projectId");
        Objects.requireNonNull(area, "area");
        Objects.requireNonNull(key, "key");
    }

    public static StorageLocation of(
        UUID projectId,
        StorageArea area,
        String key
    ) {
        return new StorageLocation(projectId, area, StorageKey.of(key));
    }
}
