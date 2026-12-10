package com.qai.artifacts.storage;

import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Storage abstraction for all Q-AI files. Implementations must guarantee:
 *
 * <ul>
 *   <li>Atomic publication: readers never observe a partially written object or directory.
 *   <li>Path safety: locations resolve strictly inside the project's area; traversal and links are rejected.
 *   <li>Project isolation: one project's location can never resolve into another project's data.
 * </ul>
 */
public interface StorageService {
    /**
     * Streams content into a temporary file and atomically moves it into place.
     *
     * @param maxBytes upper bound; the write is aborted and nothing is published when exceeded
     * @throws com.qai.common.error.QaiException STORAGE_CONFLICT if the location exists and {@code overwrite} is false
     */
    StoredObject write(
        StorageLocation location,
        InputStream content,
        long maxBytes,
        boolean overwrite
    );

    /** Opens an existing object. The caller must close the stream. */
    Optional<InputStream> read(StorageLocation location);

    boolean exists(StorageLocation location);

    /** Deletes a file or a whole directory tree. Returns false when nothing existed. */
    boolean delete(StorageLocation location);

    /** Lists file keys under {@code prefix} (or the whole area when null), relative to the area root. */
    List<StorageKey> list(
        UUID projectId,
        StorageArea area,
        StorageKey prefix,
        int limit
    );

    /**
     * Starts a staging directory for building a multi-file tree (e.g. a test repository snapshot) that is then
     * published atomically with {@link StagingDirectory#publish}.
     */
    StagingDirectory openStaging(UUID projectId, StorageArea area);

    /** Moves an object into the project's QUARANTINE area under {@code reasonKey/...} and returns the new location. */
    StorageLocation quarantine(StorageLocation location, String reasonKey);

    /** Verifies the backend is writable (used by health checks). */
    void probe();
}
