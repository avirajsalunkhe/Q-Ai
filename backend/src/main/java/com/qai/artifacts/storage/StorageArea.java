package com.qai.artifacts.storage;

/** Logical storage areas (contract: common.schema.json#/$defs/StorageArea). Directory names are fixed. */
public enum StorageArea {
    TMP_GENERATION("tmp-generation"),
    REPOSITORIES("repositories"),
    EVIDENCE("evidence"),
    EXECUTION_ARTIFACTS("execution-artifacts"),
    REPORTS("reports"),
    QUARANTINE("quarantine"),
    MANIFESTS("manifests");

    private final String directory;

    StorageArea(String directory) {
        this.directory = directory;
    }

    public String directory() {
        return directory;
    }
}
