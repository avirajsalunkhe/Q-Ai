package com.qai.artifacts.storage.s3;

import com.qai.artifacts.storage.StagingDirectory;
import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageKey;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.artifacts.storage.StoredObject;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Hybrid storage: immutable objects (evidence, execution artifacts, reports, manifests) live in an S3-compatible
 * bucket; the areas that need atomic tree publication or real files (repositories, generation trees, quarantine)
 * stay on the local filesystem, which S3 cannot provide (no atomic multi-object rename).
 *
 * <p>Guarantees kept: a PutObject is atomic (readers see the whole object or nothing); content is bounded and hashed
 * in a local temporary file before upload; {@code overwrite=false} uses a conditional write ({@code If-None-Match:
 * *}); keys are the same validated {@link StorageKey}s, under {@code <prefix>projects/<projectId>/<area>/}, so one
 * project can never address another's objects.
 */
public class S3StorageService implements StorageService {

    private static final Logger log = LoggerFactory.getLogger(
        S3StorageService.class
    );
    /** Areas stored in the bucket. */
    public static final Set<StorageArea> OBJECT_AREAS = EnumSet.of(
        StorageArea.EVIDENCE,
        StorageArea.EXECUTION_ARTIFACTS,
        StorageArea.REPORTS,
        StorageArea.MANIFESTS
    );
    private static final int BUFFER = 64 * 1024;

    private final StorageService local;
    private final S3Client s3;
    private final String bucket;
    private final String prefix;

    public S3StorageService(
        StorageService local,
        S3Client s3,
        String bucket,
        String prefix
    ) {
        this.local = local;
        this.s3 = s3;
        this.bucket = bucket;
        this.prefix = prefix;
    }

    @Override
    public StoredObject write(
        StorageLocation location,
        InputStream content,
        long maxBytes,
        boolean overwrite
    ) {
        if (!remote(location.area())) return local.write(
            location,
            content,
            maxBytes,
            overwrite
        );
        Path temp = null;
        try {
            temp = Files.createTempFile("qai-s3-", ".tmp");
            MessageDigest digest = sha256();
            long size = 0;
            try (OutputStream out = Files.newOutputStream(temp)) {
                byte[] buffer = new byte[BUFFER];
                int n;
                while ((n = content.read(buffer)) != -1) {
                    size += n;
                    if (size > maxBytes) throw new QaiException(
                        ErrorCode.PAYLOAD_TOO_LARGE,
                        "Content exceeds " + maxBytes + " bytes"
                    );
                    digest.update(buffer, 0, n);
                    out.write(buffer, 0, n);
                }
            }
            String sha = HexFormat.of().formatHex(digest.digest());
            PutObjectRequest.Builder put = PutObjectRequest.builder()
                .bucket(bucket)
                .key(key(location))
                .contentLength(size)
                .metadata(Map.of("sha256", sha));
            if (!overwrite) put.ifNoneMatch("*");
            s3.putObject(put.build(), RequestBody.fromFile(temp));
            return new StoredObject(location, size, sha);
        } catch (S3Exception e) {
            if (e.statusCode() == 412 || e.statusCode() == 409) throw new QaiException(
                ErrorCode.STORAGE_CONFLICT,
                "Object already exists at " + display(location)
            );
            throw failure("write", location, e);
        } catch (SdkException e) {
            throw failure("write", location, e);
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Storage write failed for " + display(location),
                e
            );
        } finally {
            deleteTemp(temp);
        }
    }

    @Override
    public Optional<InputStream> read(StorageLocation location) {
        if (!remote(location.area())) return local.read(location);
        try {
            return Optional.of(
                s3.getObject(
                    GetObjectRequest.builder()
                        .bucket(bucket)
                        .key(key(location))
                        .build()
                )
            );
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (SdkException e) {
            throw failure("read", location, e);
        }
    }

    @Override
    public boolean exists(StorageLocation location) {
        if (!remote(location.area())) return local.exists(location);
        try {
            return objectExists(key(location)) || !keys(key(location) + "/", 1).isEmpty();
        } catch (SdkException e) {
            throw failure("exists", location, e);
        }
    }

    /** Deletes the object and, like the local backend for directories, every object below {@code key/}. */
    @Override
    public boolean delete(StorageLocation location) {
        if (!remote(location.area())) return local.delete(location);
        try {
            List<String> doomed = new ArrayList<>();
            if (objectExists(key(location))) doomed.add(key(location));
            doomed.addAll(keys(key(location) + "/", Integer.MAX_VALUE));
            for (int i = 0; i < doomed.size(); i += 1000) {
                List<ObjectIdentifier> batch = doomed
                    .subList(i, Math.min(doomed.size(), i + 1000))
                    .stream()
                    .map(k -> ObjectIdentifier.builder().key(k).build())
                    .toList();
                s3.deleteObjects(
                    DeleteObjectsRequest.builder()
                        .bucket(bucket)
                        .delete(Delete.builder().objects(batch).quiet(true).build())
                        .build()
                );
            }
            return !doomed.isEmpty();
        } catch (SdkException e) {
            throw failure("delete", location, e);
        }
    }

    @Override
    public List<StorageKey> list(
        UUID projectId,
        StorageArea area,
        StorageKey prefixKey,
        int limit
    ) {
        if (!remote(area)) return local.list(projectId, area, prefixKey, limit);
        String base = base(projectId, area);
        try {
            List<StorageKey> out = new ArrayList<>();
            for (String k : keys(
                base + (prefixKey == null ? "" : prefixKey.value() + "/"),
                Math.max(0, limit)
            )) {
                String relative = k.substring(base.length());
                String name = relative.substring(relative.lastIndexOf('/') + 1);
                if (name.startsWith(".")) continue;
                out.add(StorageKey.of(relative));
            }
            return out;
        } catch (SdkException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Storage list failed",
                e
            );
        }
    }

    /** Tree staging needs an atomic directory rename: only the local areas support it. */
    @Override
    public StagingDirectory openStaging(UUID projectId, StorageArea area) {
        if (remote(area)) throw new IllegalStateException(
            "Staging is not available for " + area + " on object storage"
        );
        return local.openStaging(projectId, area);
    }

    /** Quarantine is local; an object from the bucket is copied there first and then removed from the bucket. */
    @Override
    public StorageLocation quarantine(
        StorageLocation location,
        String reasonKey
    ) {
        if (!remote(location.area())) return local.quarantine(location, reasonKey);
        StorageLocation target = new StorageLocation(
            location.projectId(),
            StorageArea.QUARANTINE,
            StorageKey.of(reasonKey)
                .resolve(location.area().directory())
                .resolve(location.key().value())
        );
        InputStream in = read(location).orElseThrow(() ->
            QaiException.notFound("Storage object", display(location))
        );
        try (in) {
            local.write(target, in, Long.MAX_VALUE, false);
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Storage quarantine failed for " + display(location),
                e
            );
        }
        delete(location);
        log.warn("Quarantined {} -> {}", display(location), display(target));
        return target;
    }

    @Override
    public void probe() {
        local.probe();
        try {
            s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
        } catch (SdkException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Object storage bucket is not reachable",
                e
            );
        }
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    static boolean remote(StorageArea area) {
        return OBJECT_AREAS.contains(area);
    }

    String base(UUID projectId, StorageArea area) {
        return prefix + "projects/" + projectId + "/" + area.directory() + "/";
    }

    String key(StorageLocation location) {
        return base(location.projectId(), location.area()) + location.key().value();
    }

    private boolean objectExists(String key) {
        try {
            s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
            return true;
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) return false;
            throw e;
        }
    }

    /** Object keys under {@code keyPrefix}, in lexicographic order, at most {@code limit}. */
    private List<String> keys(String keyPrefix, int limit) {
        List<String> out = new ArrayList<>();
        String token = null;
        do {
            ListObjectsV2Response page = s3.listObjectsV2(
                ListObjectsV2Request.builder()
                    .bucket(bucket)
                    .prefix(keyPrefix)
                    .maxKeys(Math.min(1000, Math.max(1, limit - out.size())))
                    .continuationToken(token)
                    .build()
            );
            for (S3Object o : page.contents()) {
                if (out.size() >= limit) return out;
                out.add(o.key());
            }
            token = Boolean.TRUE.equals(page.isTruncated())
                ? page.nextContinuationToken()
                : null;
        } while (token != null && out.size() < limit);
        return out;
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void deleteTemp(Path temp) {
        if (temp == null) return;
        try {
            Files.deleteIfExists(temp);
        } catch (IOException e) {
            log.warn("Could not delete temporary upload file {}: {}", temp, e.getMessage());
        }
    }

    private static String display(StorageLocation location) {
        return location.projectId() + ":" + location.area() + ":" + location.key();
    }

    private static QaiException failure(
        String operation,
        StorageLocation location,
        SdkException e
    ) {
        return new QaiException(
            ErrorCode.STORAGE_FAILURE,
            "Storage " + operation + " failed for " + display(location),
            e
        );
    }
}
