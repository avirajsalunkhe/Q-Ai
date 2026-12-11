package com.qai.it;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageKey;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.artifacts.storage.StoredObject;
import com.qai.artifacts.storage.s3.S3StorageService;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * The s3 storage backend against a real S3-compatible server (SeaweedFS from compose profile "s3-dev" on
 * localhost:8333, credentials QAI_S3_DEV_ACCESS_KEY / QAI_S3_DEV_SECRET_KEY). Skipped when it is not running. The
 * whole application context runs with {@code qai.storage.backend=s3}, so the configuration wiring is tested too.
 */
@RequiresInfrastructure
@EnabledIf("s3Available")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("it")
@Import(ItCleanDatabase.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3StorageIT {

    private static final String BUCKET = "qai-it-" + ItEnv.randomHex(4);
    private static final String PREFIX = "it/";

    static boolean s3Available() {
        if (ItEnv.get("QAI_S3_DEV_SECRET_KEY", null) == null) return false;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("localhost", 8333), 1000);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) throws Exception {
        ItEnv.registerCommon(registry);
        registry.add("qai.storage.backend", () -> "s3");
        registry.add("qai.storage.s3.bucket", () -> BUCKET);
        registry.add("qai.storage.s3.endpoint", () -> "http://localhost:8333");
        registry.add("qai.storage.s3.path-style", () -> "true");
        registry.add("qai.storage.s3.prefix", () -> PREFIX);
        registry.add("qai.storage.s3.access-key-id", () ->
            ItEnv.get("QAI_S3_DEV_ACCESS_KEY", "qai-dev")
        );
        registry.add("qai.storage.s3.secret-access-key", () ->
            ItEnv.get("QAI_S3_DEV_SECRET_KEY", "")
        );
        registry.add("qai.maintenance.sweep-initial-delay", () -> "PT1H");
        registry.add("qai.maintenance.reconcile-initial-delay", () -> "PT1H");
    }

    @Autowired
    StorageService storage;

    @Autowired
    S3Client s3;

    @Autowired
    TestRestTemplate http;

    private final UUID project = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();

    @BeforeAll
    void createBucket() {
        s3.createBucket(b -> b.bucket(BUCKET));
    }

    @AfterAll
    void removeBucket() {
        List<S3Object> left = s3
            .listObjectsV2(b -> b.bucket(BUCKET))
            .contents();
        for (S3Object o : left)
            s3.deleteObject(b -> b.bucket(BUCKET).key(o.key()));
        s3.deleteBucket(b -> b.bucket(BUCKET));
    }

    @Test
    void objectAreasLiveInTheBucketWithLocalSemantics() throws Exception {
        assertThat(storage).isInstanceOf(S3StorageService.class);
        storage.probe();
        assertThat(
            http
                .getForEntity("/actuator/health/readiness", String.class)
                .getStatusCode()
                .value()
        ).isEqualTo(200);

        StorageLocation shot = StorageLocation.of(
            project,
            StorageArea.EVIDENCE,
            "run-1/page/step-1.png"
        );
        byte[] content = "pixels".getBytes(StandardCharsets.UTF_8);
        StoredObject stored = storage.write(
            shot,
            new ByteArrayInputStream(content),
            1024,
            false
        );
        assertThat(stored.sizeBytes()).isEqualTo(content.length);
        assertThat(stored.sha256()).isEqualTo(sha256(content));
        assertThat(read(shot)).isEqualTo(content);
        assertThat(storage.exists(shot)).isTrue();
        assertThat(
            storage.exists(
                StorageLocation.of(project, StorageArea.EVIDENCE, "run-1")
            )
        )
            .as("directory-like prefix")
            .isTrue();

        // The object really is in the bucket, under the project's own prefix.
        assertThat(
            s3
                .listObjectsV2(b ->
                    b
                        .bucket(BUCKET)
                        .prefix(PREFIX + "projects/" + project + "/evidence/")
                )
                .contents()
        )
            .extracting(S3Object::key)
            .containsExactly(
                PREFIX +
                    "projects/" +
                    project +
                    "/evidence/run-1/page/step-1.png"
            );

        // No silent overwrite; explicit overwrite replaces.
        assertThatThrownBy(() ->
            storage.write(shot, new ByteArrayInputStream(content), 1024, false)
        )
            .isInstanceOf(QaiException.class)
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.STORAGE_CONFLICT);
        byte[] replaced = "new pixels".getBytes(StandardCharsets.UTF_8);
        storage.write(shot, new ByteArrayInputStream(replaced), 1024, true);
        assertThat(read(shot)).isEqualTo(replaced);

        // Bounded: an oversized write publishes nothing.
        StorageLocation big = StorageLocation.of(
            project,
            StorageArea.REPORTS,
            "big.json"
        );
        assertThatThrownBy(() ->
            storage.write(
                big,
                new ByteArrayInputStream(new byte[2048]),
                1024,
                false
            )
        )
            .isInstanceOf(QaiException.class)
            .extracting(e -> ((QaiException) e).code())
            .isEqualTo(ErrorCode.PAYLOAD_TOO_LARGE);
        assertThat(storage.exists(big)).isFalse();
        assertThat(storage.read(big)).isEmpty();

        // Listing is per project and area; other projects see nothing.
        storage.write(
            StorageLocation.of(
                project,
                StorageArea.EVIDENCE,
                "run-1/page/step-2.png"
            ),
            new ByteArrayInputStream(content),
            1024,
            false
        );
        assertThat(
            storage.list(
                project,
                StorageArea.EVIDENCE,
                StorageKey.of("run-1"),
                10
            )
        )
            .extracting(StorageKey::value)
            .containsExactly("run-1/page/step-1.png", "run-1/page/step-2.png");
        assertThat(
            storage.list(project, StorageArea.EVIDENCE, null, 1)
        ).hasSize(1);
        assertThat(
            storage.list(other, StorageArea.EVIDENCE, null, 10)
        ).isEmpty();
        assertThat(
            storage.read(
                StorageLocation.of(
                    other,
                    StorageArea.EVIDENCE,
                    "run-1/page/step-1.png"
                )
            )
        ).isEmpty();

        // Quarantine moves the object into the local quarantine area.
        StorageLocation moved = storage.quarantine(
            StorageLocation.of(
                project,
                StorageArea.EVIDENCE,
                "run-1/page/step-2.png"
            ),
            "suspect"
        );
        assertThat(moved.area()).isEqualTo(StorageArea.QUARANTINE);
        assertThat(read(moved)).isEqualTo(content);
        assertThat(
            storage.exists(
                StorageLocation.of(
                    project,
                    StorageArea.EVIDENCE,
                    "run-1/page/step-2.png"
                )
            )
        ).isFalse();

        // Deleting a prefix removes everything below it, like a local directory.
        assertThat(
            storage.delete(
                StorageLocation.of(project, StorageArea.EVIDENCE, "run-1")
            )
        ).isTrue();
        assertThat(storage.exists(shot)).isFalse();
        assertThat(
            storage.delete(
                StorageLocation.of(project, StorageArea.EVIDENCE, "run-1")
            )
        ).isFalse();
    }

    @Test
    void treeAreasStayOnTheLocalFilesystem() throws Exception {
        StorageLocation file = StorageLocation.of(
            project,
            StorageArea.REPOSITORIES,
            "tree/tests/a.spec.ts"
        );
        byte[] content = "test()".getBytes(StandardCharsets.UTF_8);
        storage.write(file, new ByteArrayInputStream(content), 1024, false);
        assertThat(read(file)).isEqualTo(content);
        assertThat(
            s3
                .listObjectsV2(b ->
                    b
                        .bucket(BUCKET)
                        .prefix(
                            PREFIX + "projects/" + project + "/repositories/"
                        )
                )
                .contents()
        ).isEmpty();
        assertThatThrownBy(() ->
            storage.openStaging(project, StorageArea.EVIDENCE)
        ).isInstanceOf(IllegalStateException.class);
        try (
            var staging = storage.openStaging(project, StorageArea.REPOSITORIES)
        ) {
            staging.write(
                StorageKey.of("x.txt"),
                new ByteArrayInputStream(content),
                1024
            );
            staging.publish(StorageKey.of("published"), false);
        }
        assertThat(
            read(
                StorageLocation.of(
                    project,
                    StorageArea.REPOSITORIES,
                    "published/x.txt"
                )
            )
        ).isEqualTo(content);
    }

    private byte[] read(StorageLocation location) throws IOException {
        try (InputStream in = storage.read(location).orElseThrow()) {
            return in.readAllBytes();
        }
    }

    private static String sha256(byte[] content) throws Exception {
        return HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(content)
        );
    }
}
