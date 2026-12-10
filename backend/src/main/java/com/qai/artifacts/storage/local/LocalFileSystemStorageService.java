package com.qai.artifacts.storage.local;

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
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Local filesystem storage.
 *
 * <pre>
 * {root}/.staging/                         temp files and staging trees (same filesystem => atomic rename)
 * {root}/projects/{projectId}/{area}/{key} published objects
 * </pre>
 *
 * Every write goes to {@code .staging} first, is fsynced, then renamed into place with ATOMIC_MOVE. Locations are
 * resolved from validated keys only and checked to stay inside their project's area; symbolic links on the path
 * are rejected so a link planted inside the tree cannot redirect writes elsewhere.
 */
public class LocalFileSystemStorageService implements StorageService {

    private static final Logger log = LoggerFactory.getLogger(
        LocalFileSystemStorageService.class
    );
    private static final int BUFFER = 64 * 1024;

    private final Path root;
    private final Path staging;

    public LocalFileSystemStorageService(Path configuredRoot) {
        try {
            Files.createDirectories(configuredRoot);
            this.root = configuredRoot.toRealPath();
            this.staging = Files.createDirectories(root.resolve(".staging"));
            Files.createDirectories(root.resolve("projects"));
        } catch (IOException e) {
            throw new UncheckedIOException(
                "Cannot initialise storage root " + configuredRoot,
                e
            );
        }
        log.info("Local storage initialised at {}", root);
    }

    public Path root() {
        return root;
    }

    @Override
    public StoredObject write(
        StorageLocation location,
        InputStream content,
        long maxBytes,
        boolean overwrite
    ) {
        Path target = resolve(location);
        Path temp = null;
        try {
            Files.createDirectories(target.getParent());
            assertNoLinks(
                location.projectId(),
                location.area(),
                target.getParent()
            );
            temp = Files.createTempFile(staging, "w-", ".tmp");
            WriteResult written = copyBounded(content, temp, maxBytes);
            moveIntoPlace(temp, target, overwrite);
            temp = null;
            return new StoredObject(location, written.size(), written.sha256());
        } catch (FileAlreadyExistsException e) {
            throw new QaiException(
                ErrorCode.STORAGE_CONFLICT,
                "Object already exists at " + display(location)
            );
        } catch (IOException e) {
            throw failure("write", location, e);
        } finally {
            deleteQuietly(temp);
        }
    }

    @Override
    public Optional<InputStream> read(StorageLocation location) {
        Path path = resolve(location);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try {
            return Optional.of(
                Files.newInputStream(path, StandardOpenOption.READ)
            );
        } catch (NoSuchFileException e) {
            return Optional.empty();
        } catch (IOException e) {
            throw failure("read", location, e);
        }
    }

    @Override
    public boolean exists(StorageLocation location) {
        return Files.exists(resolve(location), LinkOption.NOFOLLOW_LINKS);
    }

    @Override
    public boolean delete(StorageLocation location) {
        Path path = resolve(location);
        try {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            deleteTree(path);
            return true;
        } catch (IOException e) {
            throw failure("delete", location, e);
        }
    }

    @Override
    public List<StorageKey> list(
        UUID projectId,
        StorageArea area,
        StorageKey prefix,
        int limit
    ) {
        Path areaRoot = areaRoot(projectId, area);
        Path base =
            prefix == null ? areaRoot : areaRoot.resolve(prefix.value());
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(base)) {
            return files
                .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                .limit(Math.max(0, limit))
                .map(p ->
                    StorageKey.of(
                        areaRoot.relativize(p).toString().replace('\\', '/')
                    )
                )
                .toList();
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Storage list failed",
                e
            );
        }
    }

    @Override
    public StagingDirectory openStaging(UUID projectId, StorageArea area) {
        try {
            Path dir = Files.createDirectory(
                staging.resolve("s-" + UUID.randomUUID())
            );
            return new LocalStagingDirectory(projectId, area, dir);
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Cannot create staging directory",
                e
            );
        }
    }

    @Override
    public StorageLocation quarantine(
        StorageLocation location,
        String reasonKey
    ) {
        Path source = resolve(location);
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
            throw QaiException.notFound("Storage object", display(location));
        }
        StorageLocation target = new StorageLocation(
            location.projectId(),
            StorageArea.QUARANTINE,
            StorageKey.of(reasonKey)
                .resolve(location.area().directory())
                .resolve(location.key().value())
        );
        Path targetPath = resolve(target);
        try {
            Files.createDirectories(targetPath.getParent());
            moveIntoPlace(source, targetPath, false);
            log.warn(
                "Quarantined {} -> {}",
                display(location),
                display(target)
            );
            return target;
        } catch (FileAlreadyExistsException e) {
            throw new QaiException(
                ErrorCode.STORAGE_CONFLICT,
                "Quarantine target already exists"
            );
        } catch (IOException e) {
            throw failure("quarantine", location, e);
        }
    }

    @Override
    public void probe() {
        try {
            Path probe = Files.createTempFile(staging, "probe-", ".tmp");
            Files.delete(probe);
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Storage root is not writable",
                e
            );
        }
    }

    // --- path resolution -------------------------------------------------------------------------------------

    Path areaRoot(UUID projectId, StorageArea area) {
        return root
            .resolve("projects")
            .resolve(projectId.toString())
            .resolve(area.directory());
    }

    Path resolve(StorageLocation location) {
        Path areaRoot = areaRoot(location.projectId(), location.area());
        Path target = areaRoot.resolve(location.key().value()).normalize();
        if (!target.startsWith(areaRoot) || target.equals(areaRoot)) {
            throw new QaiException(
                ErrorCode.STORAGE_PATH_REJECTED,
                "Location escapes its storage area"
            );
        }
        assertNoLinks(location.projectId(), location.area(), target);
        return target;
    }

    /** Rejects symbolic links on any existing component between the storage root and {@code path}. */
    private void assertNoLinks(UUID projectId, StorageArea area, Path path) {
        Path relative = root.relativize(path);
        Path current = root;
        for (Path part : relative) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) {
                log.error(
                    "Symbolic link rejected in storage path: project={} area={}",
                    projectId,
                    area
                );
                throw new QaiException(
                    ErrorCode.STORAGE_PATH_REJECTED,
                    "Symbolic links are not allowed in storage"
                );
            }
            if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
        }
    }

    // --- IO helpers ------------------------------------------------------------------------------------------

    private record WriteResult(long size, String sha256) {}

    private static WriteResult copyBounded(
        InputStream in,
        Path temp,
        long maxBytes
    ) throws IOException {
        MessageDigest digest = sha256();
        long total = 0;
        try (
            FileChannel channel = FileChannel.open(
                temp,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
            );
            OutputStream out = Channels.newOutputStream(channel)
        ) {
            byte[] buffer = new byte[BUFFER];
            int n;
            while ((n = in.read(buffer)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new QaiException(
                        ErrorCode.PAYLOAD_TOO_LARGE,
                        "Content exceeds " + maxBytes + " bytes"
                    );
                }
                digest.update(buffer, 0, n);
                out.write(buffer, 0, n);
            }
            out.flush();
            channel.force(true);
        }
        return new WriteResult(
            total,
            HexFormat.of().formatHex(digest.digest())
        );
    }

    /**
     * Atomic rename into place. Without overwrite the move fails if the target exists (FileAlreadyExistsException).
     * ATOMIC_MOVE may silently replace on POSIX, so it is only used when replacing is intended.
     */
    private static void moveIntoPlace(
        Path source,
        Path target,
        boolean overwrite
    ) throws IOException {
        if (overwrite) {
            try {
                Files.move(
                    source,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                );
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException(
                    "Storage root must be a single filesystem supporting atomic rename",
                    e
                );
            }
        } else {
            Files.move(source, target);
        }
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path);
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            deleteTree(path);
        } catch (IOException e) {
            log.warn(
                "Could not delete temporary storage path {}",
                path.getFileName(),
                e
            );
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String display(StorageLocation location) {
        return (
            location.projectId() + ":" + location.area() + ":" + location.key()
        );
    }

    private static QaiException failure(
        String operation,
        StorageLocation location,
        IOException e
    ) {
        return new QaiException(
            ErrorCode.STORAGE_FAILURE,
            "Storage " + operation + " failed for " + display(location),
            e
        );
    }

    // --- staging ---------------------------------------------------------------------------------------------

    private final class LocalStagingDirectory implements StagingDirectory {

        private final UUID projectId;
        private final StorageArea area;
        private final Path dir;
        private boolean closed;

        private LocalStagingDirectory(
            UUID projectId,
            StorageArea area,
            Path dir
        ) {
            this.projectId = projectId;
            this.area = area;
            this.dir = dir;
        }

        @Override
        public StoredObject write(
            StorageKey relativeKey,
            InputStream content,
            long maxBytes
        ) {
            ensureOpen();
            Path target = dir.resolve(relativeKey.value()).normalize();
            if (!target.startsWith(dir) || target.equals(dir)) {
                throw new QaiException(
                    ErrorCode.STORAGE_PATH_REJECTED,
                    "Key escapes the staging directory"
                );
            }
            try {
                Files.createDirectories(target.getParent());
                Files.createFile(target);
                WriteResult written = copyBounded(content, target, maxBytes);
                return new StoredObject(
                    new StorageLocation(projectId, area, relativeKey),
                    written.size(),
                    written.sha256()
                );
            } catch (FileAlreadyExistsException e) {
                throw new QaiException(
                    ErrorCode.STORAGE_CONFLICT,
                    "Duplicate key in staging: " + relativeKey
                );
            } catch (IOException e) {
                throw new QaiException(
                    ErrorCode.STORAGE_FAILURE,
                    "Staging write failed",
                    e
                );
            }
        }

        @Override
        public StorageLocation publish(StorageKey targetKey, boolean replace) {
            ensureOpen();
            StorageLocation location = new StorageLocation(
                projectId,
                area,
                targetKey
            );
            Path target = resolve(location);
            Path displaced = null;
            try {
                Files.createDirectories(target.getParent());
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    if (!replace) {
                        throw new QaiException(
                            ErrorCode.STORAGE_CONFLICT,
                            "Target already exists: " + display(location)
                        );
                    }
                    displaced = staging.resolve("old-" + UUID.randomUUID());
                    Files.move(
                        target,
                        displaced,
                        StandardCopyOption.ATOMIC_MOVE
                    );
                }
                try {
                    Files.move(dir, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException e) {
                    if (displaced != null) {
                        Files.move(
                            displaced,
                            target,
                            StandardCopyOption.ATOMIC_MOVE
                        );
                        displaced = null;
                    }
                    throw e;
                }
                closed = true;
                return location;
            } catch (IOException e) {
                throw failure("publish", location, e);
            } finally {
                deleteQuietly(displaced);
            }
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                deleteQuietly(dir);
            }
        }

        private void ensureOpen() {
            if (closed) {
                throw new IllegalStateException(
                    "Staging directory already published or closed"
                );
            }
        }
    }
}
