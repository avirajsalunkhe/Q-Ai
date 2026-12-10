package com.qai.testrepository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.artifacts.storage.StagingDirectory;
import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageKey;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.artifacts.storage.StoredObject;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Atomic, versioned publication of a project's Playwright repository ({@code tests/} in the REPOSITORIES area).
 *
 * <ol>
 *   <li>Content-addressed blobs of every new file version are written to {@code history/} (immutable).
 *   <li>Prepare (tx 1, head row locked): the full plan is journaled as a PREPARED publication; a project has at
 *       most one, so publications are serialised and a stale base is detected.
 *   <li>The new tree (files + manifest) is built in staging and swapped in with an atomic rename.
 *   <li>Commit (tx 2): scripts, versions, case mappings, manifest row and head; the publication becomes
 *       COMMITTED.
 * </ol>
 *
 * A failure before the swap aborts the publication and leaves the active tree untouched. A crash between the swap
 * and the commit is recovered from the journal: the on-disk manifest tells whether the swap happened (roll
 * forward) or not (abort). {@link #verifyTree} rebuilds the tree from the head's plan and the blobs whenever the
 * on-disk manifest does not match the database.
 */
@Service
public class PublicationService {

    private static final Logger log = LoggerFactory.getLogger(
        PublicationService.class
    );
    public static final long MAX_FILE_BYTES = 400_000;
    public static final int MAX_FILES = 600;
    static final String TREE = "tests";
    /** A PREPARED publication younger than this may still be in flight; recovery leaves it alone. */
    static final Duration IN_FLIGHT = Duration.ofMinutes(5);

    /** A file of the new tree as the caller wants it. */
    public record FileSpec(
        String path,
        String sha256,
        long size,
        String source,
        List<PlanCase> cases
    ) {}

    public record PlanCase(UUID caseId, String key, String title) {}

    /** A file of the journaled plan (identity and version decided at prepare time). */
    public record PlanFile(
        String path,
        String kind,
        String category,
        String sha256,
        long size,
        String source,
        UUID scriptId,
        int version,
        boolean changed,
        List<PlanCase> cases
    ) {}

    public record Plan(List<PlanFile> files, List<UUID> removed) {}

    /**
     * @param expectedBase the head the files were built against (a newer head is STALE), or null for any
     * @param contents new file contents by SHA-256 (files whose blob already exists need none)
     */
    public record PublishCommand(
        UUID projectId,
        String kind,
        UUID runId,
        Integer rollbackOf,
        Integer expectedBase,
        List<FileSpec> files,
        Map<String, byte[]> contents,
        String createdBy
    ) {}

    public enum Status {
        PUBLISHED,
        UNCHANGED,
        STALE,
    }

    public record Outcome(
        Status status,
        UUID publicationId,
        int number,
        int added,
        int updated,
        int unchanged,
        int removed,
        String manifestSha256
    ) {}

    public record Head(int number, String manifestSha256) {}

    private record Prepared(
        UUID id,
        UUID projectId,
        int number,
        int base,
        String kind,
        UUID runId,
        Plan plan,
        Instant createdAt,
        String createdBy,
        int added,
        int updated
    ) {}

    private record Row(
        UUID id,
        String path,
        String status,
        int version,
        String sha256,
        String source
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final StorageService storage;
    private final ProjectEventLog events;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final Map<UUID, ReentrantLock> locks = new ConcurrentHashMap<>();

    public PublicationService(
        NamedParameterJdbcTemplate jdbc,
        StorageService storage,
        ProjectEventLog events,
        ObjectMapper json,
        Clock clock,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.events = events;
        this.json = json;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    // --- blobs -------------------------------------------------------------------------------------------------

    public static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(bytes)
            );
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    static StorageLocation blob(UUID projectId, String sha) {
        if (
            sha == null || !sha.matches("^[0-9a-f]{64}$")
        ) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "Invalid content hash"
        );
        return StorageLocation.of(
            projectId,
            StorageArea.REPOSITORIES,
            "history/" + sha.substring(0, 2) + "/" + sha
        );
    }

    /** Stores an immutable file version (no-op when it already exists). */
    public String storeBlob(UUID projectId, byte[] content) {
        if (content.length > MAX_FILE_BYTES) throw new QaiException(
            ErrorCode.PAYLOAD_TOO_LARGE,
            "Repository files are limited to " + MAX_FILE_BYTES + " bytes"
        );
        String sha = sha256(content);
        StorageLocation location = blob(projectId, sha);
        if (!storage.exists(location)) {
            try {
                storage.write(
                    location,
                    new ByteArrayInputStream(content),
                    MAX_FILE_BYTES,
                    false
                );
            } catch (QaiException e) {
                // A concurrent writer stored the same content first: identical by construction.
                if (e.code() != ErrorCode.STORAGE_CONFLICT) throw e;
            }
        }
        return sha;
    }

    /** The content of a stored file version. */
    public Optional<String> readBlob(UUID projectId, String sha) {
        Optional<InputStream> in = storage.read(blob(projectId, sha));
        if (in.isEmpty()) return Optional.empty();
        try (InputStream stream = in.get()) {
            byte[] bytes = stream.readNBytes((int) MAX_FILE_BYTES + 1);
            if (!sha256(bytes).equals(sha)) throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Stored file version does not match its hash"
            );
            return Optional.of(new String(bytes, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Cannot read a stored file version",
                e
            );
        }
    }

    // --- publication -------------------------------------------------------------------------------------------

    public Head head(UUID projectId) {
        List<Head> rows = jdbc.query(
            "SELECT publication_number, manifest_sha256 FROM repository_heads WHERE project_id = :p",
            p(projectId),
            (rs, i) -> new Head(rs.getInt(1), rs.getString(2))
        );
        return rows.isEmpty() ? new Head(0, null) : rows.get(0);
    }

    /** Publishes the complete new tree described by the command (see the class comment for the protocol). */
    public Outcome publish(PublishCommand cmd) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException(
            "Repository publication runs its own transactions around the file swap; call it outside a transaction"
        );
        if (cmd.files().size() > MAX_FILES) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "A repository holds at most " + MAX_FILES + " files"
        );
        ReentrantLock lock = locks.computeIfAbsent(cmd.projectId(), k ->
            new ReentrantLock()
        );
        lock.lock();
        try {
            // Publications another instance may still be finishing are left alone (prepare then reports a conflict).
            recoverProject(cmd.projectId(), IN_FLIGHT);
            for (Map.Entry<String, byte[]> c : cmd.contents().entrySet()) {
                String stored = storeBlob(cmd.projectId(), c.getValue());
                if (!stored.equals(c.getKey())) throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "File content does not match its hash"
                );
            }
            for (FileSpec f : cmd.files()) {
                if (
                    !storage.exists(blob(cmd.projectId(), f.sha256()))
                ) throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "No content for " + f.path()
                );
            }
            Object prepared = tx.execute(s -> prepare(cmd));
            if (prepared instanceof Outcome outcome) {
                if (outcome.status() == Status.UNCHANGED) verifyTree(
                    cmd.projectId()
                );
                return outcome;
            }
            Prepared pub = (Prepared) prepared;
            String manifestSha;
            try {
                manifestSha = swap(pub);
            } catch (RuntimeException e) {
                abort(pub, e.getMessage());
                verifyTree(cmd.projectId());
                throw e;
            }
            tx.executeWithoutResult(s -> commit(pub, manifestSha));
            return new Outcome(
                Status.PUBLISHED,
                pub.id(),
                pub.number(),
                pub.added(),
                pub.updated(),
                pub.plan().files().size() - pub.added() - pub.updated(),
                pub.plan().removed().size(),
                manifestSha
            );
        } finally {
            lock.unlock();
        }
    }

    /** Tx 1: plan against the locked head. Returns an Outcome (UNCHANGED / STALE) or a Prepared publication. */
    private Object prepare(PublishCommand cmd) {
        UUID projectId = cmd.projectId();
        Instant now = now();
        jdbc.update(
            "INSERT IGNORE INTO repository_heads (project_id, publication_number, updated_at) VALUES (:p, 0, :now)",
            p(projectId).addValue("now", Timestamp.from(now))
        );
        Integer head = jdbc.queryForObject(
            "SELECT publication_number FROM repository_heads WHERE project_id = :p FOR UPDATE",
            p(projectId),
            Integer.class
        );
        int base = head == null ? 0 : head;
        if (cmd.expectedBase() != null && cmd.expectedBase() != base) {
            return new Outcome(Status.STALE, null, base, 0, 0, 0, 0, null);
        }
        Long open = jdbc.queryForObject(
            "SELECT COUNT(*) FROM repository_publications WHERE project_id = :p AND state = 'PREPARED'",
            p(projectId),
            Long.class
        );
        if (open != null && open > 0) throw new QaiException(
            ErrorCode.CONFLICT,
            "Another publication of this repository is in progress"
        );
        Map<String, Row> byPath = new HashMap<>();
        jdbc.query(
            "SELECT id, script_path, status, current_version, content_sha256, source FROM test_scripts WHERE project_id = :p",
            p(projectId),
            rs -> {
                byPath.put(
                    rs.getString(2),
                    new Row(
                        UUID.fromString(rs.getString(1)),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getInt(4),
                        rs.getString(5),
                        rs.getString(6)
                    )
                );
            }
        );
        List<FileSpec> specs = new ArrayList<>(cmd.files());
        specs.sort(Comparator.comparing(FileSpec::path));
        Set<String> seen = new HashSet<>();
        Set<UUID> mapped = new HashSet<>();
        List<PlanFile> files = new ArrayList<>();
        int added = 0;
        int updated = 0;
        int unchanged = 0;
        for (FileSpec f : specs) {
            ScriptPaths.Classified c = ScriptPaths.classify(f.path());
            if ("MANIFEST".equals(c.kind())) throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "The manifest is written by the publication"
            );
            if (
                !seen.add(f.path().toLowerCase(Locale.ROOT))
            ) throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Duplicate repository path " + f.path()
            );
            List<PlanCase> cases = new ArrayList<>();
            for (PlanCase pc : f.cases() == null
                ? List.<PlanCase>of()
                : f.cases()) {
                if (!mapped.add(pc.caseId())) throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Test case " +
                        pc.caseId() +
                        " is automated by more than one test"
                );
                cases.add(pc);
            }
            Row row = byPath.get(f.path());
            boolean active = row != null && "ACTIVE".equals(row.status());
            if (active && row.sha256().equals(f.sha256())) {
                unchanged++;
                files.add(
                    new PlanFile(
                        f.path(),
                        c.kind(),
                        c.category(),
                        f.sha256(),
                        f.size(),
                        row.source(),
                        row.id(),
                        row.version(),
                        false,
                        cases
                    )
                );
            } else {
                if (active) updated++;
                else added++;
                files.add(
                    new PlanFile(
                        f.path(),
                        c.kind(),
                        c.category(),
                        f.sha256(),
                        f.size(),
                        f.source() == null ? "GENERATED" : f.source(),
                        row == null ? Ids.newId() : row.id(),
                        row == null ? 1 : row.version() + 1,
                        true,
                        cases
                    )
                );
            }
        }
        List<UUID> removed = byPath
            .values()
            .stream()
            .filter(
                r ->
                    "ACTIVE".equals(r.status()) &&
                    !seen.contains(r.path().toLowerCase(Locale.ROOT))
            )
            .map(Row::id)
            .sorted()
            .toList();
        if (added + updated + removed.size() == 0) {
            return new Outcome(
                Status.UNCHANGED,
                null,
                base,
                0,
                0,
                unchanged,
                0,
                null
            );
        }
        Prepared pub = new Prepared(
            Ids.newId(),
            projectId,
            base + 1,
            base,
            cmd.kind(),
            cmd.runId(),
            new Plan(files, removed),
            now,
            cmd.createdBy(),
            added,
            updated
        );
        jdbc.update(
            "INSERT INTO repository_publications (id, project_id, publication_number, base_number, kind, state, run_id, " +
                "rollback_of, plan, added, updated, removed, file_count, created_by, created_at) VALUES (:id, :p, :n, :b, :k, " +
                "'PREPARED', :run, :rb, CAST(:plan AS JSON), :a, :u, :r, :c, :by, :now)",
            p(projectId)
                .addValue("id", pub.id().toString())
                .addValue("n", pub.number())
                .addValue("b", base)
                .addValue("k", cmd.kind())
                .addValue(
                    "run",
                    cmd.runId() == null ? null : cmd.runId().toString()
                )
                .addValue("rb", cmd.rollbackOf())
                .addValue("plan", write(pub.plan()))
                .addValue("a", added)
                .addValue("u", updated)
                .addValue("r", removed.size())
                .addValue("c", files.size())
                .addValue("by", cmd.createdBy())
                .addValue("now", Timestamp.from(now))
        );
        return pub;
    }

    /** Builds the new tree in staging and swaps it in. Returns the manifest hash. */
    private String swap(Prepared pub) {
        byte[] manifest = manifest(pub);
        String manifestSha = sha256(manifest);
        storage.write(
            StorageLocation.of(
                pub.projectId(),
                StorageArea.MANIFESTS,
                "publications/" + pub.number() + ".json"
            ),
            new ByteArrayInputStream(manifest),
            MAX_FILE_BYTES * MAX_FILES,
            true
        );
        try (
            StagingDirectory staging = storage.openStaging(
                pub.projectId(),
                StorageArea.REPOSITORIES
            )
        ) {
            for (PlanFile f : pub.plan().files()) {
                try (
                    InputStream in = storage
                        .read(blob(pub.projectId(), f.sha256()))
                        .orElseThrow(() ->
                            new QaiException(
                                ErrorCode.STORAGE_FAILURE,
                                "Missing file version " + f.path()
                            )
                        )
                ) {
                    StoredObject stored = staging.write(
                        StorageKey.of(f.path()),
                        in,
                        MAX_FILE_BYTES
                    );
                    if (
                        !stored.sha256().equals(f.sha256())
                    ) throw new QaiException(
                        ErrorCode.STORAGE_FAILURE,
                        "Stored file version of " +
                            f.path() +
                            " does not match its hash"
                    );
                } catch (IOException e) {
                    throw new QaiException(
                        ErrorCode.STORAGE_FAILURE,
                        "Cannot read a stored file version",
                        e
                    );
                }
            }
            staging.write(
                StorageKey.of(ScriptPaths.MANIFEST),
                new ByteArrayInputStream(manifest),
                MAX_FILE_BYTES * MAX_FILES
            );
            staging.publish(StorageKey.of(TREE), true);
        }
        return manifestSha;
    }

    /** Tx 2: the database follows the swapped tree. Idempotent (a COMMITTED publication is left alone). */
    private void commit(Prepared pub, String manifestSha) {
        UUID projectId = pub.projectId();
        jdbc.queryForObject(
            "SELECT publication_number FROM repository_heads WHERE project_id = :p FOR UPDATE",
            p(projectId),
            Integer.class
        );
        List<String> state = jdbc.queryForList(
            "SELECT state FROM repository_publications WHERE id = :id FOR UPDATE",
            p(projectId).addValue("id", pub.id().toString()),
            String.class
        );
        if (state.isEmpty() || !"PREPARED".equals(state.get(0))) return;
        Timestamp now = Timestamp.from(now());
        Set<String> existing = new HashSet<>(
            jdbc.queryForList(
                "SELECT id FROM test_scripts WHERE project_id = :p",
                p(projectId),
                String.class
            )
        );
        int specs = 0;
        for (PlanFile f : pub.plan().files()) {
            if ("SPEC".equals(f.kind())) specs++;
            if (!f.changed()) continue;
            MapSqlParameterSource row = p(projectId)
                .addValue("id", f.scriptId().toString())
                .addValue("path", f.path())
                .addValue("kind", f.kind())
                .addValue("category", f.category())
                .addValue("v", f.version())
                .addValue("sha", f.sha256())
                .addValue("size", f.size())
                .addValue("source", f.source())
                .addValue("now", now);
            if (existing.contains(f.scriptId().toString())) {
                jdbc.update(
                    "UPDATE test_scripts SET status = 'ACTIVE', kind = :kind, category = :category, current_version = :v, " +
                        "content_sha256 = :sha, size_bytes = :size, source = :source, updated_at = :now, version = version + 1 " +
                        "WHERE project_id = :p AND id = :id",
                    row
                );
            } else {
                jdbc.update(
                    "INSERT INTO test_scripts (id, project_id, test_case_id, language, framework, kind, category, script_path, " +
                        "status, source, current_version, content_sha256, size_bytes, created_at, updated_at) VALUES (:id, :p, NULL, " +
                        "'TYPESCRIPT', 'PLAYWRIGHT', :kind, :category, :path, 'ACTIVE', :source, :v, :sha, :size, :now, :now)",
                    row
                );
            }
            jdbc.update(
                "INSERT IGNORE INTO test_script_versions (id, project_id, test_script_id, version_number, content_sha256, " +
                    "storage_key, size_bytes, source, publication_number, run_id, created_by, created_at) VALUES (:vid, :p, :id, " +
                    ":v, :sha, :key, :size, :source, :n, :run, :by, :now)",
                row
                    .addValue("vid", Ids.newId().toString())
                    .addValue("key", blob(projectId, f.sha256()).key().value())
                    .addValue("n", pub.number())
                    .addValue(
                        "run",
                        pub.runId() == null ? null : pub.runId().toString()
                    )
                    .addValue("by", pub.createdBy())
            );
        }
        if (!pub.plan().removed().isEmpty()) {
            jdbc.update(
                "UPDATE test_scripts SET status = 'DEPRECATED', updated_at = :now, version = version + 1 " +
                    "WHERE project_id = :p AND id IN (:ids)",
                p(projectId)
                    .addValue("now", now)
                    .addValue(
                        "ids",
                        pub
                            .plan()
                            .removed()
                            .stream()
                            .map(UUID::toString)
                            .toList()
                    )
            );
        }
        // Case mappings follow the published tree exactly (cases deleted meanwhile are skipped).
        jdbc.update(
            "DELETE FROM test_script_cases WHERE project_id = :p",
            p(projectId)
        );
        List<MapSqlParameterSource> mappings = new ArrayList<>();
        for (PlanFile f : pub.plan().files()) {
            for (PlanCase c : f.cases()) {
                mappings.add(
                    p(projectId)
                        .addValue("c", c.caseId().toString())
                        .addValue("s", f.scriptId().toString())
                        .addValue("t", truncate(c.title(), 600))
                        .addValue("now", now)
                );
            }
        }
        if (!mappings.isEmpty()) {
            jdbc.batchUpdate(
                "INSERT INTO test_script_cases (project_id, test_case_id, test_script_id, test_title, created_at) " +
                    "SELECT :p, c.id, :s, :t, :now FROM test_cases c WHERE c.project_id = :p AND c.id = :c",
                mappings.toArray(MapSqlParameterSource[]::new)
            );
        }
        jdbc.update(
            "INSERT INTO repository_manifests (id, project_id, manifest_version, storage_key, content_sha256, script_count, " +
                "created_by, created_at) VALUES (:id, :p, :n, :key, :sha, :count, :by, :now)",
            p(projectId)
                .addValue("id", Ids.newId().toString())
                .addValue("n", pub.number())
                .addValue("key", "publications/" + pub.number() + ".json")
                .addValue("sha", manifestSha)
                .addValue("count", specs)
                .addValue("by", pub.createdBy())
                .addValue("now", now)
        );
        jdbc.update(
            "UPDATE repository_heads SET publication_number = :n, manifest_sha256 = :sha, updated_at = :now WHERE project_id = :p",
            p(projectId)
                .addValue("n", pub.number())
                .addValue("sha", manifestSha)
                .addValue("now", now)
        );
        jdbc.update(
            "UPDATE repository_publications SET state = 'COMMITTED', manifest_sha256 = :sha, finished_at = :now WHERE id = :id",
            p(projectId)
                .addValue("id", pub.id().toString())
                .addValue("sha", manifestSha)
                .addValue("now", now)
        );
        events.append(
            EventDraft.of(
                "repository.published",
                projectId,
                EventStage.PUBLICATION,
                EventSeverity.INFO,
                "Repository version " +
                    pub.number() +
                    " published (" +
                    pub.kind().toLowerCase(Locale.ROOT) +
                    ", " +
                    pub.plan().files().size() +
                    " files)"
            ).withMetadata(
                Map.of(
                    "publication",
                    pub.number(),
                    "kind",
                    pub.kind(),
                    "files",
                    pub.plan().files().size(),
                    "removed",
                    pub.plan().removed().size()
                )
            )
        );
        log.info(
            "Repository published: project={} publication={} kind={}",
            projectId,
            pub.number(),
            pub.kind()
        );
    }

    private void abort(Prepared pub, String reason) {
        tx.executeWithoutResult(s ->
            jdbc.update(
                "UPDATE repository_publications SET state = 'ABORTED', error = :e, finished_at = :now WHERE id = :id AND state = 'PREPARED'",
                p(pub.projectId())
                    .addValue("id", pub.id().toString())
                    .addValue(
                        "e",
                        truncate(reason == null ? "aborted" : reason, 2000)
                    )
                    .addValue("now", Timestamp.from(now()))
            )
        );
        log.warn(
            "Repository publication aborted: project={} publication={}",
            pub.projectId(),
            pub.number()
        );
    }

    // --- manifest ----------------------------------------------------------------------------------------------

    /** manifests/manifest.json (contract: RepositoryManifest). Deterministic for a publication, so it can be rebuilt. */
    private byte[] manifest(Prepared pub) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("schemaVersion", 1);
        m.put("projectId", pub.projectId().toString());
        m.put("publication", pub.number());
        m.put("previousPublication", pub.base());
        m.put(
            "publishedAt",
            pub.createdAt().truncatedTo(ChronoUnit.MILLIS).toString()
        );
        List<Map<String, Object>> files = new ArrayList<>();
        List<Map<String, Object>> tests = new ArrayList<>();
        for (PlanFile f : pub.plan().files()) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("path", f.path());
            e.put("kind", f.kind());
            e.put("sha256", f.sha256());
            e.put("size", f.size());
            e.put("scriptId", f.scriptId().toString());
            e.put("version", f.version());
            e.put("source", f.source());
            files.add(e);
            for (PlanCase c : f.cases()) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("caseId", c.caseId().toString());
                if (c.key() != null) t.put("key", c.key());
                t.put("path", f.path());
                t.put("title", c.title());
                tests.add(t);
            }
        }
        m.put("files", files);
        m.put("tests", tests);
        try {
            return json.writerWithDefaultPrettyPrinter().writeValueAsBytes(m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Manifest not serialisable", e);
        }
    }

    // --- recovery ----------------------------------------------------------------------------------------------

    /** Finishes or aborts PREPARED publications older than {@code minAge} (all of them with Duration.ZERO). */
    public int recoverProject(UUID projectId, Duration minAge) {
        List<Prepared> open = preparedOf(
            "project_id = :p AND state = 'PREPARED' AND created_at <= :before",
            p(projectId).addValue("before", Timestamp.from(now().minus(minAge)))
        );
        for (Prepared pub : open) recover(pub);
        return open.size();
    }

    /** Scheduled recovery across projects (publications left PREPARED by a crash). */
    public int recoverStale() {
        List<Prepared> open = preparedOf(
            "state = 'PREPARED' AND created_at <= :before",
            new MapSqlParameterSource(
                "before",
                Timestamp.from(now().minus(IN_FLIGHT))
            )
        );
        int done = 0;
        for (Prepared pub : open) {
            ReentrantLock lock = locks.computeIfAbsent(pub.projectId(), k ->
                new ReentrantLock()
            );
            if (!lock.tryLock()) continue;
            try {
                recover(pub);
                done++;
            } finally {
                lock.unlock();
            }
        }
        return done;
    }

    private void recover(Prepared pub) {
        Optional<Integer> onDisk = manifestPublication(pub.projectId());
        if (onDisk.isPresent() && onDisk.get() == pub.number()) {
            byte[] manifest = manifest(pub);
            tx.executeWithoutResult(s -> commit(pub, sha256(manifest)));
            log.warn(
                "Recovered publication {} of project {} (rolled forward)",
                pub.number(),
                pub.projectId()
            );
            events.append(
                EventDraft.of(
                    "repository.recovered",
                    pub.projectId(),
                    EventStage.PUBLICATION,
                    EventSeverity.WARN,
                    "Interrupted publication " + pub.number() + " was completed"
                )
            );
        } else {
            abort(pub, "Interrupted before the repository was swapped");
            verifyTree(pub.projectId());
        }
    }

    private List<Prepared> preparedOf(
        String where,
        MapSqlParameterSource params
    ) {
        return jdbc.query(
            "SELECT id, project_id, publication_number, base_number, kind, run_id, CAST(plan AS CHAR) plan, created_at, created_by, added, updated " +
                "FROM repository_publications WHERE " +
                where +
                " ORDER BY publication_number LIMIT 50",
            params,
            (rs, i) ->
                new Prepared(
                    UUID.fromString(rs.getString(1)),
                    UUID.fromString(rs.getString(2)),
                    rs.getInt(3),
                    rs.getInt(4),
                    rs.getString(5),
                    rs.getString(6) == null
                        ? null
                        : UUID.fromString(rs.getString(6)),
                    read(rs.getString(7)),
                    rs.getTimestamp(8).toInstant(),
                    rs.getString(9),
                    rs.getInt(10),
                    rs.getInt(11)
                )
        );
    }

    private Optional<Integer> manifestPublication(UUID projectId) {
        Optional<byte[]> bytes = manifestOnDisk(projectId);
        if (bytes.isEmpty()) return Optional.empty();
        try {
            Object n = json
                .readValue(bytes.get(), Map.class)
                .get("publication");
            return n instanceof Number num
                ? Optional.of(num.intValue())
                : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private Optional<byte[]> manifestOnDisk(UUID projectId) {
        Optional<InputStream> in = storage.read(
            StorageLocation.of(
                projectId,
                StorageArea.REPOSITORIES,
                TREE + "/" + ScriptPaths.MANIFEST
            )
        );
        if (in.isEmpty()) return Optional.empty();
        try (InputStream stream = in.get()) {
            return Optional.of(stream.readAllBytes());
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /**
     * Makes the on-disk tree match the head: rebuilds it from the head publication's plan and the stored blobs
     * when the manifest is missing or differs. Returns true when a rebuild happened.
     */
    public boolean verifyTree(UUID projectId) {
        Head head = head(projectId);
        if (head.number() == 0) return false;
        Optional<byte[]> onDisk = manifestOnDisk(projectId);
        if (
            onDisk.isPresent() &&
            sha256(onDisk.get()).equals(head.manifestSha256())
        ) return false;
        return rebuildTree(projectId);
    }

    /**
     * Rebuilds the on-disk tree from the head publication's plan and its hash-checked blobs, whatever is on disk
     * (repository reconciliation). Returns false when there is nothing to rebuild from.
     */
    public boolean rebuildTree(UUID projectId) {
        Head head = head(projectId);
        if (head.number() == 0) return false;
        List<Prepared> committed = preparedOf(
            "project_id = :p AND publication_number = :n AND state = 'COMMITTED'",
            p(projectId).addValue("n", head.number())
        );
        if (committed.isEmpty()) {
            log.error(
                "Repository head {} of project {} has no committed publication",
                head.number(),
                projectId
            );
            return false;
        }
        Prepared pub = committed.get(0);
        String sha = swap(pub);
        if (!sha.equals(head.manifestSha256())) log.error(
            "Rebuilt manifest of project {} differs from the recorded hash",
            projectId
        );
        events.append(
            EventDraft.of(
                "repository.restored",
                projectId,
                EventStage.PUBLICATION,
                EventSeverity.WARN,
                "The repository folder did not match version " +
                    head.number() +
                    " and was rebuilt from history"
            )
        );
        log.warn(
            "Repository tree of project {} rebuilt from publication {}",
            projectId,
            head.number()
        );
        return true;
    }

    /** The plan of a committed publication (rollback source). */
    public Optional<Plan> committedPlan(UUID projectId, int number) {
        return preparedOf(
            "project_id = :p AND publication_number = :n AND state = 'COMMITTED'",
            p(projectId).addValue("n", number)
        )
            .stream()
            .findFirst()
            .map(Prepared::plan);
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Plan not serialisable", e);
        }
    }

    private Plan read(String value) {
        try {
            return json.readValue(value, Plan.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored publication plan is unreadable",
                e
            );
        }
    }

    static String truncate(String s, int max) {
        return s == null ? "" : s.length() <= max ? s : s.substring(0, max);
    }

    static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }
}
