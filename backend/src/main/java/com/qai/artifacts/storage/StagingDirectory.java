package com.qai.artifacts.storage;

import java.io.InputStream;

/**
 * A private, invisible build area. Files written here are invisible to readers until {@link #publish} moves the
 * whole tree into place atomically. Closing without publishing discards everything.
 */
public interface StagingDirectory extends AutoCloseable {
    StoredObject write(
        StorageKey relativeKey,
        InputStream content,
        long maxBytes
    );

    /**
     * Atomically publishes the staged tree at {@code targetKey}.
     *
     * @param replace when true an existing tree at the target is replaced (the old tree is removed afterwards)
     */
    StorageLocation publish(StorageKey targetKey, boolean replace);

    /** Discards unpublished content. Idempotent. */
    @Override
    void close();
}
