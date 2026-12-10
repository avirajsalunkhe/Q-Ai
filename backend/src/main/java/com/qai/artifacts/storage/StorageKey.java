package com.qai.artifacts.storage;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * A validated, normalized relative storage key such as {@code runs/2026-12-10/step-1.png}. Rejects absolute
 * paths, traversal ({@code .}/{@code ..}), backslashes, drive letters, empty segments, hidden files and any
 * character outside {@code [A-Za-z0-9._-]}. Same rule as the contracts' storageKey pattern.
 */
public record StorageKey(String value) {
    public static final int MAX_LENGTH = 512;
    public static final int MAX_DEPTH = 16;
    private static final Pattern SEGMENT = Pattern.compile(
        "^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$"
    );
    /** Device names Windows resolves regardless of extension (CON, NUL.txt, COM1, ...). */
    private static final Pattern WINDOWS_RESERVED = Pattern.compile(
        "^(?i)(CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9])(\\..*)?$"
    );

    public StorageKey {
        validate(value);
    }

    public static StorageKey of(String value) {
        return new StorageKey(value);
    }

    public List<String> segments() {
        return Arrays.asList(value.split("/"));
    }

    /** Returns a child key {@code this/child}. */
    public StorageKey resolve(String child) {
        return new StorageKey(value + "/" + child);
    }

    private static void validate(String value) {
        if (value == null || value.isEmpty()) {
            throw reject("key must not be empty");
        }
        if (value.length() > MAX_LENGTH) {
            throw reject("key longer than " + MAX_LENGTH + " characters");
        }
        String[] segments = value.split("/", -1);
        if (segments.length > MAX_DEPTH) {
            throw reject("key deeper than " + MAX_DEPTH + " segments");
        }
        for (String segment : segments) {
            if (!SEGMENT.matcher(segment).matches()) {
                throw reject("invalid segment '" + abbreviate(segment) + "'");
            }
            if (WINDOWS_RESERVED.matcher(segment).matches()) {
                throw reject("reserved device name '" + segment + "'");
            }
        }
    }

    private static String abbreviate(String s) {
        return s.length() > 40 ? s.substring(0, 40) + "..." : s;
    }

    private static QaiException reject(String reason) {
        return new QaiException(
            ErrorCode.STORAGE_PATH_REJECTED,
            "Invalid storage key: " + reason
        );
    }

    @Override
    public String toString() {
        return value;
    }
}
