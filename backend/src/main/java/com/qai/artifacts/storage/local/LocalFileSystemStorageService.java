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
 *
 * optional dedicated roots (Phase 7 workspace layout):
 * {repositoriesRoot}/{projectId}/{key}     REPOSITORIES (e.g. workspace/projects/{projectId}/tests/...)
 * {temporaryRoot}/{runId}/{key}            TMP_GENERATION (e.g. workspace/temporary/{runId}/tests/...)
 * {eachRoot}/.staging/                     temp files and staging trees of that root
 * </pre>
 *
 * Every write goes to the {@code .staging} directory of its root first, is fsynced, then renamed into place with
 * ATOMIC_MOVE. Locations are resolved from validated keys only and checked to stay inside their project's area;
 * symbolic links on the path are rejected so a link planted inside the tree cannot redirect writes elsewhere. The
 * temporary root is shared by projects, so its first key segment is a run directory that carries an owner marker
 * (a hidden file keys can never address): a location of another project's run directory is rejected.
 */
public class LocalFileSystemStorageService implements StorageService {

    private static final Logger log = LoggerFactory.getLogger(
        LocalFileSystemStorageService.class
    );
    private static final int BUFFER = 64 * 1024;
    static final String OWNER_MARKER = ".owner";

    private final Path root;
    private final Path staging;
    /** Null when REPOSITORIES uses the default layout under {@code root}. */
    private final Path repositoriesRoot;
    private final Path repositoriesStaging;
    /** Null when TMP_GENERATION uses the default layout under {@code root}. */
    private final Path temporaryRoot;
    private final Path temporaryStaging;

    public LocalFileSystemStorageService(Path configuredRoot) {
        this(configuredRoot, null, null);
    }

    /**
     * @param repositoriesRoot dedicated root of the REPOSITORIES area (one directory per project), or null
     * @param temporaryRoot dedicated root of the TMP_GENERATION area (one owner-marked directory per run), or null
     */
    public LocalFileSystemStorageService(
        Path configuredRoot,
        Path repositoriesRoot,
        Path temporaryRoot
    ) {
        this.root = initRoot(configuredRoot);
        this.staging = initStaging(root);
        try {
            Files.createDirectories(root.resolve("projects"));
        } catch (IOException e) {
            throw new UncheckedIOException(
                "Cannot initialise storage root " + configuredRoot,
                e
            );
        }
        this.repositoriesRoot =
            repositoriesRoot == null ? null : initRoot(repositoriesRoot);
        this.repositoriesStaging =
            this.repositoriesRoot == null
                ? staging
                : initStaging(this.repositoriesRoot);
        this.temporaryRoot =
            temporaryRoot == null ? null : initRoot(temporaryRoot);
        this.temporaryStaging =
            this.temporaryRoot == null
                ? staging
                : initStaging(this.temporaryRoot);
        log.info(
            "Local storage initialised at {} (repositories: {}, temporary: {})",
            root,
            this.repositoriesRoot == null ? "default" : this.repositoriesRoot,
            this.temporaryRoot == null ? "default" : this.temporaryRoot
        );
    }

    private static Path initRoot(Path configured) {
        try {
            Files.createDirectories(configured);
            return configured.toRealPath();
        } catch (IOException e) {
            throw new UncheckedIOException(
                "Cannot initialise storage root " + configured,
                e
            );
        }
    }

    private static Path initStaging(Path base) {
        try {
            return Files.createDirectories(base.resolve(".staging"));
        } catch (IOException e) {
            throw new UncheckedIOException(
                "Cannot initialise staging directory under " + base,
                e
            );
        }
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
            requireRunScoped(location);
            claimRunDirectory(
                location.projectId(),
                location.area(),
                location.key()
            );
            Files.createDirectories(target.getParent());
            assertNoLinks(
                location.projectId(),
                location.area(),
                target.getParent()
            );
            temp = Files.createTempFile(
                stagingOf(location.area()),
                "w-",
                ".tmp"
            );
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
        if (prefix == null && isShared(area)) {
            // Only this project's run directories of the shared temporary root.
            List<StorageKey> out = new java.util.ArrayList<>();
            try (Stream<Path> runs = Files.list(areaRoot)) {
                for (Path run : runs.sorted().toList()) {
                    String name = run.getFileName().toString();
                    if (
                        name.startsWith(".") ||
                        !Files.isDirectory(run, LinkOption.NOFOLLOW_LINKS) ||
                        !ownedBy(run, projectId)
                    ) continue;
                    out.addAll(
                        list(
                            projectId,
                            area,
                            StorageKey.of(name),
                            limit - out.size()
                        )
                    );
                    if (out.size() >= limit) break;
                }
            } catch (IOException e) {
                throw new QaiException(
                    ErrorCode.STORAGE_FAILURE,
                    "Storage list failed",
                    e
                );
            }
            return out;
        }
        Path base =
            prefix == null
                ? areaRoot
                : resolve(new StorageLocation(projectId, area, prefix));
        if (!Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(base)) {
            return files
                .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                .filter(p -> !p.getFileName().toString().startsWith("."))
                .sorted()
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
                stagingOf(area).resolve("s-" + UUID.randomUUID())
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
            for (Path dir : List.of(
                staging,
                repositoriesStaging,
                temporaryStaging
            )) {
                Files.delete(Files.createTempFile(dir, "probe-", ".tmp"));
            }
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
        if (area == StorageArea.REPOSITORIES && repositoriesRoot != null) {
            return repositoriesRoot.resolve(projectId.toString());
        }
        if (isShared(area)) {
            return temporaryRoot;
        }
        return root
            .resolve("projects")
            .resolve(projectId.toString())
            .resolve(area.directory());
    }

    /** The root directory an area lives under (its staging directory is on the same filesystem). */
    private Path baseOf(StorageArea area) {
        if (area == StorageArea.REPOSITORIES && repositoriesRoot != null) {
            return repositoriesRoot;
        }
        return isShared(area) ? temporaryRoot : root;
    }

    private Path stagingOf(StorageArea area) {
        if (area == StorageArea.REPOSITORIES) return repositoriesStaging;
        if (area == StorageArea.TMP_GENERATION) return temporaryStaging;
        return staging;
    }

    /** TMP_GENERATION with a dedicated root: run directories of all projects share it. */
    private boolean isShared(StorageArea area) {
        return area == StorageArea.TMP_GENERATION && temporaryRoot != null;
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
        if (isShared(location.area())) {
            Path run = areaRoot.resolve(location.key().segments().get(0));
            if (
                Files.exists(run, LinkOption.NOFOLLOW_LINKS) &&
                !ownedBy(run, location.projectId())
            ) {
                log.error(
                    "Run directory of another project rejected: project={}",
                    location.projectId()
                );
                throw new QaiException(
                    ErrorCode.STORAGE_PATH_REJECTED,
                    "Location belongs to another project"
                );
            }
        }
        return target;
    }

    /** Files in the shared temporary root live inside a run directory, never directly in the root. */
    private void requireRunScoped(StorageLocation location) {
        if (isShared(location.area()) && location.key().segments().size() < 2) {
            throw new QaiException(
                ErrorCode.STORAGE_PATH_REJECTED,
                "Temporary files must be inside a run directory"
            );
        }
    }

    /** Creates the run directory of a shared-area key with this project's owner marker (no-op elsewhere). */
    private void claimRunDirectory(
        UUID projectId,
        StorageArea area,
        StorageKey key
    ) throws IOException {
        if (!isShared(area)) return;
        Path run = Files.createDirectories(
            temporaryRoot.resolve(key.segments().get(0))
        );
        writeOwner(run, projectId);
    }

    private static void writeOwner(
        Path dir,
        UUID projectId
    ) throws IOException {
        Path marker = dir.resolve(OWNER_MARKER);
        try {
            Files.writeString(
                marker,
                projectId.toString(),
                StandardOpenOption.CREATE_NEW,
                StandardOpenOption.WRITE
            );
        } catch (FileAlreadyExistsException e) {
            if (!ownedBy(dir, projectId)) {
                throw new QaiException(
                    ErrorCode.STORAGE_PATH_REJECTED,
                    "Location belongs to another project"
                );
            }
        }
    }

    private static boolean ownedBy(Path runDirectory, UUID projectId) {
        Path marker = runDirectory.resolve(OWNER_MARKER);
        try {
            return (
                Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) &&
                Files.readString(marker).strip().equals(projectId.toString())
            );
        } catch (IOException e) {
            return false;
        }
    }

    /** Rejects symbolic links on any existing component between the area's root and {@code path}. */
    private void assertNoLinks(UUID projectId, StorageArea area, Path path) {
        Path base = baseOf(area);
        Path relative = base.relativize(path);
        Path current = base;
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
                if (isShared(area)) {
                    if (targetKey.segments().size() == 1) {
                        // The staged tree becomes the run directory itself: it carries the owner marker.
                        writeOwner(dir, projectId);
                    } else {
                        claimRunDirectory(projectId, area, targetKey);
                    }
                }
                Files.createDirectories(target.getParent());
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    if (!replace) {
                        throw new QaiException(
                            ErrorCode.STORAGE_CONFLICT,
                            "Target already exists: " + display(location)
                        );
                    }
                    displaced = stagingOf(area).resolve(
                        "old-" + UUID.randomUUID()
                    );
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
