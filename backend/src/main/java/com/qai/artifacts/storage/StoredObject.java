package com.qai.artifacts.storage;

/** Result of a completed write: where it landed, its size and SHA-256 (lower-case hex). */
public record StoredObject(
    StorageLocation location,
    long sizeBytes,
    String sha256
) {}
