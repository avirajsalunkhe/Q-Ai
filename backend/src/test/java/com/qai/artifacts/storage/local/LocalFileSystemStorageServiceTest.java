package com.qai.artifacts.storage.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import com.qai.artifacts.storage.StagingDirectory;
import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageKey;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StoredObject;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalFileSystemStorageServiceTest {

    @TempDir
    Path tempDir;

    LocalFileSystemStorageService storage;
    final UUID projectA = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-00000000000a"
    );
    final UUID projectB = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-00000000000b"
    );

    @BeforeEach
    void setUp() {
        storage = new LocalFileSystemStorageService(tempDir.resolve("storage"));
    }

    private static InputStream bytes(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String read(InputStream in) throws IOException {
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void writesReadsAndHashesAtomically() throws IOException {
        StorageLocation loc = StorageLocation.of(
            projectA,
            StorageArea.EVIDENCE,
            "run-1/step-1.txt"
        );
        StoredObject stored = storage.write(loc, bytes("hello"), 1024, false);

        assertThat(stored.sizeBytes()).isEqualTo(5);
        assertThat(stored.sha256()).isEqualTo(
            "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
        );
        assertThat(read(storage.read(loc).orElseThrow())).isEqualTo("hello");
        assertThat(
            storage
                .root()
                .resolve("projects/" + projectA + "/evidence/run-1/step-1.txt")
        ).exists();
        try (
            Stream<Path> leftovers = Files.list(
                storage.root().resolve(".staging")
            )
        ) {
            assertThat(leftovers).as("no temp files left behind").isEmpty();
        }
    }

    @Test
    void refusesToOverwriteUnlessAsked() throws IOException {
        StorageLocation loc = StorageLocation.of(
            projectA,
            StorageArea.REPORTS,
            "report.html"
        );
        storage.write(loc, bytes("v1"), 1024, false);
        assertThatThrownBy(() -> storage.write(loc, bytes("v2"), 1024, false))
            .isInstanceOf(QaiException.class)
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.STORAGE_CONFLICT);
        storage.write(loc, bytes("v2"), 1024, true);
        assertThat(read(storage.read(loc).orElseThrow())).isEqualTo("v2");
    }

    @Test
    void abortsOversizedWritesWithoutPublishing() throws IOException {
        StorageLocation loc = StorageLocation.of(
            projectA,
            StorageArea.TMP_GENERATION,
            "big.bin"
        );
        assertThatThrownBy(() ->
            storage.write(loc, bytes("0123456789"), 5, false)
        )
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.PAYLOAD_TOO_LARGE);
        assertThat(storage.exists(loc)).isFalse();
        try (
            Stream<Path> leftovers = Files.list(
                storage.root().resolve(".staging")
            )
        ) {
            assertThat(leftovers).isEmpty();
        }
    }

    @Test
    void isolatesProjects() {
        storage.write(
            StorageLocation.of(projectA, StorageArea.EVIDENCE, "secret.txt"),
            bytes("a"),
            10,
            false
        );
        assertThat(
            storage.exists(
                StorageLocation.of(projectB, StorageArea.EVIDENCE, "secret.txt")
            )
        ).isFalse();
        assertThat(
            storage.list(projectB, StorageArea.EVIDENCE, null, 100)
        ).isEmpty();
        assertThat(storage.list(projectA, StorageArea.EVIDENCE, null, 100))
            .extracting(StorageKey::value)
            .containsExactly("secret.txt");
    }

    @Test
    void rejectsSymbolicLinksInsideTheTree() throws IOException {
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Path areaRoot = Files.createDirectories(
            storage.areaRoot(projectA, StorageArea.EVIDENCE)
        );
        try {
            Files.createSymbolicLink(areaRoot.resolve("escape"), outside);
        } catch (UnsupportedOperationException | IOException e) {
            assumeThat(false)
                .as(
                    "symbolic links not permitted on this host: " +
                        e.getMessage()
                )
                .isTrue();
        }
        assertThatThrownBy(() ->
            storage.write(
                StorageLocation.of(
                    projectA,
                    StorageArea.EVIDENCE,
                    "escape/pwned.txt"
                ),
                bytes("x"),
                10,
                false
            )
        )
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.STORAGE_PATH_REJECTED);
        try (Stream<Path> files = Files.list(outside)) {
            assertThat(files).isEmpty();
        }
    }

    @Test
    void publishesStagedTreesAtomicallyAndReplacesOnRequest() throws IOException {
        StorageKey target = StorageKey.of("snapshots/v1");
        try (
            StagingDirectory staging = storage.openStaging(
                projectA,
                StorageArea.REPOSITORIES
            )
        ) {
            staging.write(
                StorageKey.of("tests/login.spec.ts"),
                bytes("test-1"),
                1024
            );
            staging.write(
                StorageKey.of("playwright.config.ts"),
                bytes("cfg"),
                1024
            );
            assertThat(
                storage.exists(
                    new StorageLocation(
                        projectA,
                        StorageArea.REPOSITORIES,
                        target
                    )
                )
            ).isFalse();
            staging.publish(target, false);
        }
        StorageLocation file = StorageLocation.of(
            projectA,
            StorageArea.REPOSITORIES,
            "snapshots/v1/tests/login.spec.ts"
        );
        assertThat(read(storage.read(file).orElseThrow())).isEqualTo("test-1");

        try (
            StagingDirectory second = storage.openStaging(
                projectA,
                StorageArea.REPOSITORIES
            )
        ) {
            second.write(
                StorageKey.of("tests/login.spec.ts"),
                bytes("test-2"),
                1024
            );
            assertThatThrownBy(() -> second.publish(target, false))
                .extracting(e -> ((QaiException) e).code())
                .isEqualTo(ErrorCode.STORAGE_CONFLICT);
            second.publish(target, true);
        }
        assertThat(read(storage.read(file).orElseThrow())).isEqualTo("test-2");
        assertThat(
            storage.exists(
                StorageLocation.of(
                    projectA,
                    StorageArea.REPOSITORIES,
                    "snapshots/v1/playwright.config.ts"
                )
            )
        )
            .as("replaced tree does not keep files of the old tree")
            .isFalse();
    }

    @Test
    void discardsUnpublishedStagingOnClose() throws IOException {
        try (
            StagingDirectory staging = storage.openStaging(
                projectA,
                StorageArea.TMP_GENERATION
            )
        ) {
            staging.write(StorageKey.of("draft.ts"), bytes("x"), 10);
        }
        try (
            Stream<Path> leftovers = Files.list(
                storage.root().resolve(".staging")
            )
        ) {
            assertThat(leftovers).isEmpty();
        }
    }

    @Test
    void quarantinesObjects() {
        StorageLocation loc = StorageLocation.of(
            projectA,
            StorageArea.REPOSITORIES,
            "tests/evil.spec.ts"
        );
        storage.write(loc, bytes("eval()"), 100, false);
        StorageLocation q = storage.quarantine(loc, "policy-violation");
        assertThat(storage.exists(loc)).isFalse();
        assertThat(q.area()).isEqualTo(StorageArea.QUARANTINE);
        assertThat(q.key().value()).isEqualTo(
            "policy-violation/repositories/tests/evil.spec.ts"
        );
        assertThat(storage.exists(q)).isTrue();
    }

    @Test
    void deleteRemovesFilesAndTrees() {
        storage.write(
            StorageLocation.of(projectA, StorageArea.REPORTS, "r/1.html"),
            bytes("1"),
            10,
            false
        );
        storage.write(
            StorageLocation.of(projectA, StorageArea.REPORTS, "r/2.html"),
            bytes("2"),
            10,
            false
        );
        assertThat(
            storage.delete(
                StorageLocation.of(projectA, StorageArea.REPORTS, "r")
            )
        ).isTrue();
        assertThat(
            storage.delete(
                StorageLocation.of(projectA, StorageArea.REPORTS, "r")
            )
        ).isFalse();
        assertThat(
            storage.list(projectA, StorageArea.REPORTS, null, 10)
        ).isEmpty();
    }

    @Test
    void probeSucceedsOnWritableRoot() {
        storage.probe();
    }
}
