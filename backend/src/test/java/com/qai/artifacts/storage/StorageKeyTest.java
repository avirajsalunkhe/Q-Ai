package com.qai.artifacts.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StorageKeyTest {

    @ParameterizedTest
    @ValueSource(
        strings = {
            "a",
            "report.html",
            "runs/2026-12-10/step_1.png",
            "A/b-c/d.e.f",
            "x1/x2/x3",
        }
    )
    void acceptsSafeRelativeKeys(String key) {
        assertThat(StorageKey.of(key).value()).isEqualTo(key);
    }

    @ParameterizedTest
    @ValueSource(
        strings = {
            "",
            "/abs",
            "../up",
            "a/../b",
            "a/./b",
            ".",
            "..",
            ".hidden",
            "a//b",
            "a/",
            "a\\b",
            "C:/win",
            "c:",
            "a b",
            "naïve",
            "a/%2e%2e/b",
            "CON",
            "nul.txt",
            "a/COM1",
            "lpt9.log",
        }
    )
    void rejectsUnsafeKeys(String key) {
        assertThatThrownBy(() -> StorageKey.of(key))
            .isInstanceOf(QaiException.class)
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.STORAGE_PATH_REJECTED);
    }

    @ParameterizedTest
    @ValueSource(ints = { 17, 30 })
    void rejectsKeysThatAreTooDeep(int depth) {
        String key = String.join(
            "/",
            java.util.Collections.nCopies(depth, "d")
        );
        assertThatThrownBy(() -> StorageKey.of(key)).isInstanceOf(
            QaiException.class
        );
    }

    @org.junit.jupiter.api.Test
    void rejectsNull() {
        assertThatThrownBy(() -> StorageKey.of(null)).isInstanceOf(
            QaiException.class
        );
    }
}
