package com.qai.testrepository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.web.PageResponse;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.testrepository.PublicationService.FileSpec;
import com.qai.testrepository.PublicationService.Plan;
import com.qai.testrepository.PublicationService.PlanFile;
import com.qai.testrepository.PublicationService.PublishCommand;
import com.qai.testrepository.PublicationService.Status;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** The project's test repository: tree, files, versions, publications, rollback and quarantined code. */
@Service
public class RepositoryService {

    /** contract: test-script.schema.json#/$defs/RepositoryEntry */
    public record Entry(
        UUID scriptId,
        String path,
        String kind,
        String category,
        String status,
        int currentVersion,
        String contentSha256,
        long sizeBytes,
        String source,
        int caseCount,
        Instant updatedAt
    ) {}

    /** contract: RepositoryTree */
    public record Tree(
        int publicationNumber,
        String manifestSha256,
        Instant publishedAt,
        List<Entry> files
    ) {}

    /** contract: MappedCase */
    public record MappedCase(
        UUID testCaseId,
        String key,
        String title,
        String status,
        String testTitle
    ) {}

    /** contract: ScriptVersion */
    public record Version(
        int versionNumber,
        String contentSha256,
        long sizeBytes,
        String source,
        Integer publicationNumber,
        UUID runId,
        String createdBy,
        Instant createdAt
    ) {}

    /** contract: ScriptFile */
    public record FileView(
        Entry entry,
        String content,
        List<MappedCase> cases,
        List<Version> versions
    ) {}

    /** contract: ScriptVersionComparison */
    public record Comparison(
        UUID scriptId,
        String path,
        int from,
        int to,
        String fromContent,
        String toContent
    ) {}

    /** contract: RepositoryPublication */
    public record PublicationView(
        UUID id,
        int number,
        String kind,
        String state,
        UUID runId,
        Integer rollbackOf,
        int added,
        int updated,
        int removed,
        int fileCount,
        String manifestSha256,
        String createdBy,
        Instant createdAt,
        Instant finishedAt
    ) {}

    /** contract: QuarantineEntry */
    public record QuarantineView(
        UUID id,
        UUID runId,
        UUID testCaseId,
        String testCaseKey,
        String path,
        String stage,
        List<Map<String, Object>> diagnostics,
        String content,
        Instant createdAt,
        Instant resolvedAt
    ) {}

    /** An active file with what a generation or validation run needs (internal). */
    public record ActiveFile(
        UUID scriptId,
        String path,
        String kind,
        String sha256,
        long size,
        int version,
        String source,
        List<PublicationService.PlanCase> cases
    ) {}

    private static final String ENTRY_COLUMNS =
        "s.id, s.script_path, s.kind, s.category, s.status, s.current_version, s.content_sha256, s.size_bytes, s.source, " +
        "s.updated_at, (SELECT COUNT(*) FROM test_script_cases m WHERE m.project_id = s.project_id AND m.test_script_id = s.id) cases";

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final PublicationService publications;
    private final StorageService storage;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;

    public RepositoryService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        PublicationService publications,
        StorageService storage,
        ProjectEventLog events,
        AuditService audit,
        ObjectMapper json,
        Clock clock,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.publications = publications;
        this.storage = storage;
        this.events = events;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    // --- reads -------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Tree tree(UUID projectId) {
        access.require(projectId, Permission.SCRIPT_READ);
        PublicationService.Head head = publications.head(projectId);
        List<Instant> at = jdbc.query(
            "SELECT finished_at FROM repository_publications WHERE project_id = :p AND publication_number = :n",
            p(projectId).addValue("n", head.number()),
            (rs, i) ->
                rs.getTimestamp(1) == null
                    ? null
                    : rs.getTimestamp(1).toInstant()
        );
        List<Entry> files = jdbc.query(
            "SELECT " +
                ENTRY_COLUMNS +
                " FROM test_scripts s WHERE s.project_id = :p AND s.status = 'ACTIVE' " +
                "ORDER BY s.script_path LIMIT " +
                PublicationService.MAX_FILES,
            p(projectId),
            (rs, i) -> entry(rs)
        );
        return new Tree(
            head.number(),
            head.manifestSha256(),
            at.isEmpty() ? null : at.get(0),
            files
        );
    }

    @Transactional(readOnly = true)
    public FileView file(UUID projectId, UUID scriptId) {
        access.require(projectId, Permission.SCRIPT_READ);
        Entry entry = entry(projectId, scriptId);
        List<MappedCase> cases = jdbc.query(
            "SELECT c.id, c.case_key, c.title, c.status, m.test_title FROM test_script_cases m JOIN test_cases c " +
                "ON c.project_id = m.project_id AND c.id = m.test_case_id WHERE m.project_id = :p AND m.test_script_id = :s " +
                "ORDER BY CAST(SUBSTRING(c.case_key, 4) AS UNSIGNED)",
            p(projectId).addValue("s", scriptId.toString()),
            (rs, i) ->
                new MappedCase(
                    UUID.fromString(rs.getString(1)),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5)
                )
        );
        List<Version> versions = jdbc.query(
            "SELECT version_number, content_sha256, size_bytes, source, publication_number, run_id, created_by, created_at " +
                "FROM test_script_versions WHERE project_id = :p AND test_script_id = :s ORDER BY version_number DESC LIMIT 100",
            p(projectId).addValue("s", scriptId.toString()),
            (rs, i) ->
                new Version(
                    rs.getInt(1),
                    rs.getString(2),
                    rs.getLong(3),
                    rs.getString(4),
                    (Integer) rs.getObject(5),
                    rs.getString(6) == null
                        ? null
                        : UUID.fromString(rs.getString(6)),
                    rs.getString(7),
                    rs.getTimestamp(8).toInstant()
                )
        );
        return new FileView(
            entry,
            content(projectId, entry.contentSha256()),
            cases,
            versions
        );
    }

    @Transactional(readOnly = true)
    public Comparison compare(UUID projectId, UUID scriptId, int from, int to) {
        access.require(projectId, Permission.SCRIPT_READ);
        Entry entry = entry(projectId, scriptId);
        return new Comparison(
            scriptId,
            entry.path(),
            from,
            to,
            versionContent(projectId, scriptId, from),
            versionContent(projectId, scriptId, to)
        );
    }

    @Transactional(readOnly = true)
    public PageResponse<PublicationView> publicationList(
        UUID projectId,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.SCRIPT_READ);
        int s =
            size == null || size < 1
                ? 25
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM repository_publications WHERE project_id = :p",
            p(projectId),
            Long.class
        );
        List<PublicationView> items = jdbc.query(
            "SELECT id, publication_number, kind, state, run_id, rollback_of, added, updated, removed, file_count, " +
                "manifest_sha256, created_by, created_at, finished_at FROM repository_publications WHERE project_id = :p " +
                "ORDER BY publication_number DESC LIMIT :limit OFFSET :offset",
            p(projectId)
                .addValue("limit", s)
                .addValue("offset", (long) pg * s),
            (rs, i) -> publication(rs)
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public PageResponse<QuarantineView> quarantine(
        UUID projectId,
        boolean openOnly,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.SCRIPT_READ);
        int s =
            size == null || size < 1
                ? 25
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        String where =
            " WHERE q.project_id = :p" +
            (openOnly ? " AND q.resolved_at IS NULL" : "");
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM script_quarantine q" + where,
            p(projectId),
            Long.class
        );
        List<QuarantineView> items = jdbc.query(
            "SELECT q.id, q.run_id, q.test_case_id, c.case_key, q.path, q.stage, CAST(q.diagnostics AS CHAR) d, q.storage_key, " +
                "q.created_at, q.resolved_at FROM script_quarantine q LEFT JOIN test_cases c ON c.project_id = q.project_id " +
                "AND c.id = q.test_case_id" +
                where +
                " ORDER BY q.created_at DESC, q.id LIMIT :limit OFFSET :offset",
            p(projectId)
                .addValue("limit", s)
                .addValue("offset", (long) pg * s),
            (rs, i) ->
                new QuarantineView(
                    UUID.fromString(rs.getString(1)),
                    UUID.fromString(rs.getString(2)),
                    rs.getString(3) == null
                        ? null
                        : UUID.fromString(rs.getString(3)),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6),
                    diagnostics(rs.getString(7)),
                    rs.getString(8) == null
                        ? null
                        : quarantined(projectId, rs.getString(8)),
                    rs.getTimestamp(9).toInstant(),
                    rs.getTimestamp(10) == null
                        ? null
                        : rs.getTimestamp(10).toInstant()
                )
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    // --- changes -----------------------------------------------------------------------------------------------

    /** Publishes the tree of an earlier committed publication as a new version (history is never rewritten). */
    public PublicationView rollback(UUID projectId, int number) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        Plan plan = publications
            .committedPlan(projectId, number)
            .orElseThrow(() ->
                QaiException.notFound("Repository version", number)
            );
        List<FileSpec> files = new ArrayList<>();
        for (PlanFile f : plan.files())
            files.add(
                new FileSpec(
                    f.path(),
                    f.sha256(),
                    f.size(),
                    "ROLLBACK",
                    f.cases()
                )
            );
        PublicationService.Outcome outcome = publications.publish(
            new PublishCommand(
                projectId,
                "ROLLBACK",
                null,
                number,
                null,
                files,
                Map.of(),
                user.userId().toString()
            )
        );
        if (outcome.status() == Status.UNCHANGED) throw new QaiException(
            ErrorCode.CONFLICT,
            "The repository already matches version " + number
        );
        // publish() runs outside a transaction (it holds the repository lock across the file swap); audit and
        // event are recorded in their own short transaction once the publication is committed.
        tx.executeWithoutResult(s -> {
            audit.record(
                Actor.user(user.userId()),
                "repository.rollback",
                "repository",
                projectId.toString(),
                projectId,
                Outcome.SUCCESS,
                Map.of("to", number, "publication", outcome.number())
            );
            events.append(
                EventDraft.of(
                    "repository.rolled_back",
                    projectId,
                    EventStage.PUBLICATION,
                    EventSeverity.INFO,
                    "Repository rolled back to version " +
                        number +
                        " (published as version " +
                        outcome.number() +
                        ")"
                )
            );
        });
        return jdbc
            .query(
                "SELECT id, publication_number, kind, state, run_id, rollback_of, added, updated, removed, file_count, " +
                    "manifest_sha256, created_by, created_at, finished_at FROM repository_publications WHERE id = :id",
                p(projectId).addValue("id", outcome.publicationId().toString()),
                (rs, i) -> publication(rs)
            )
            .get(0);
    }

    @Transactional
    public void dismissQuarantine(UUID projectId, UUID id) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        int n = jdbc.update(
            "UPDATE script_quarantine SET resolved_at = :now WHERE project_id = :p AND id = :id AND resolved_at IS NULL",
            p(projectId)
                .addValue("id", id.toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
        if (n == 0) throw QaiException.notFound("Quarantine entry", id);
        audit.record(
            Actor.user(user.userId()),
            "script.quarantine_dismissed",
            "script_quarantine",
            id.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
    }

    // --- internal API for script runs (callers check permissions) -----------------------------------------------

    public List<ActiveFile> activeFiles(UUID projectId) {
        Map<UUID, List<PublicationService.PlanCase>> cases =
            new LinkedHashMap<>();
        jdbc.query(
            "SELECT m.test_script_id, m.test_case_id, c.case_key, m.test_title FROM test_script_cases m JOIN test_cases c " +
                "ON c.project_id = m.project_id AND c.id = m.test_case_id WHERE m.project_id = :p",
            p(projectId),
            rs -> {
                cases
                    .computeIfAbsent(UUID.fromString(rs.getString(1)), k ->
                        new ArrayList<>()
                    )
                    .add(
                        new PublicationService.PlanCase(
                            UUID.fromString(rs.getString(2)),
                            rs.getString(3),
                            rs.getString(4)
                        )
                    );
            }
        );
        return jdbc.query(
            "SELECT id, script_path, kind, content_sha256, size_bytes, current_version, source FROM test_scripts " +
                "WHERE project_id = :p AND status = 'ACTIVE' ORDER BY script_path",
            p(projectId),
            (rs, i) -> {
                UUID id = UUID.fromString(rs.getString(1));
                return new ActiveFile(
                    id,
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getLong(5),
                    rs.getInt(6),
                    rs.getString(7),
                    cases.getOrDefault(id, List.of())
                );
            }
        );
    }

    /** The content of a stored file version (by hash). */
    public String content(UUID projectId, String sha256) {
        return publications
            .readBlob(projectId, sha256)
            .orElseThrow(() ->
                new QaiException(
                    ErrorCode.STORAGE_FAILURE,
                    "A stored file version is missing"
                )
            );
    }

    /** Entry of a file of the project (any status). */
    public Entry entry(UUID projectId, UUID scriptId) {
        List<Entry> rows = jdbc.query(
            "SELECT " +
                ENTRY_COLUMNS +
                " FROM test_scripts s WHERE s.project_id = :p AND s.id = :id",
            p(projectId).addValue("id", scriptId.toString()),
            (rs, i) -> entry(rs)
        );
        if (rows.isEmpty()) throw QaiException.notFound(
            "Test script",
            scriptId
        );
        return rows.get(0);
    }

    /** Keeps code that failed validation for review (never published). */
    public UUID recordQuarantine(
        UUID projectId,
        UUID runId,
        UUID testCaseId,
        String path,
        String stage,
        List<Map<String, Object>> diagnostics,
        String content
    ) {
        UUID id = Ids.newId();
        String key = null;
        String sha = null;
        if (content != null && !content.isEmpty()) {
            byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
            key = "scripts/" + runId + "/" + id + ".txt";
            sha = storage
                .write(
                    StorageLocation.of(projectId, StorageArea.QUARANTINE, key),
                    new ByteArrayInputStream(bytes),
                    PublicationService.MAX_FILE_BYTES,
                    false
                )
                .sha256();
        }
        Long known =
            testCaseId == null
                ? 0L
                : jdbc.queryForObject(
                      "SELECT COUNT(*) FROM test_cases WHERE project_id = :p AND id = :c",
                      p(projectId).addValue("c", testCaseId.toString()),
                      Long.class
                  );
        jdbc.update(
            "INSERT INTO script_quarantine (id, project_id, run_id, test_case_id, path, stage, diagnostics, storage_key, " +
                "content_sha256, created_at) VALUES (:id, :p, :run, :c, :path, :stage, CAST(:d AS JSON), :key, :sha, :now)",
            p(projectId)
                .addValue("id", id.toString())
                .addValue("run", runId.toString())
                .addValue(
                    "c",
                    known != null && known > 0 ? testCaseId.toString() : null
                )
                .addValue(
                    "path",
                    path == null ? null : PublicationService.truncate(path, 300)
                )
                .addValue("stage", PublicationService.truncate(stage, 32))
                .addValue(
                    "d",
                    write(diagnostics == null ? List.of() : diagnostics)
                )
                .addValue("key", key)
                .addValue("sha", sha)
                .addValue("now", Timestamp.from(clock.instant()))
        );
        return id;
    }

    // --- helpers -----------------------------------------------------------------------------------------------

    private String versionContent(UUID projectId, UUID scriptId, int version) {
        List<String> sha = jdbc.queryForList(
            "SELECT content_sha256 FROM test_script_versions WHERE project_id = :p AND test_script_id = :s AND version_number = :v",
            p(projectId)
                .addValue("s", scriptId.toString())
                .addValue("v", version),
            String.class
        );
        if (sha.isEmpty()) throw QaiException.notFound(
            "Script version",
            version
        );
        return content(projectId, sha.get(0));
    }

    private String quarantined(UUID projectId, String key) {
        Optional<InputStream> in = storage.read(
            StorageLocation.of(projectId, StorageArea.QUARANTINE, key)
        );
        if (in.isEmpty()) return null;
        try (InputStream stream = in.get()) {
            return new String(
                stream.readNBytes((int) PublicationService.MAX_FILE_BYTES),
                StandardCharsets.UTF_8
            );
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Cannot read quarantined code",
                e
            );
        }
    }

    private static Entry entry(ResultSet rs) throws SQLException {
        return new Entry(
            UUID.fromString(rs.getString(1)),
            rs.getString(2),
            rs.getString(3),
            rs.getString(4),
            rs.getString(5),
            rs.getInt(6),
            rs.getString(7),
            rs.getLong(8),
            rs.getString(9),
            rs.getInt(11),
            rs.getTimestamp(10).toInstant()
        );
    }

    private static PublicationView publication(
        ResultSet rs
    ) throws SQLException {
        return new PublicationView(
            UUID.fromString(rs.getString(1)),
            rs.getInt(2),
            rs.getString(3),
            rs.getString(4),
            rs.getString(5) == null ? null : UUID.fromString(rs.getString(5)),
            (Integer) rs.getObject(6),
            rs.getInt(7),
            rs.getInt(8),
            rs.getInt(9),
            rs.getInt(10),
            rs.getString(11),
            rs.getString(12),
            rs.getTimestamp(13).toInstant(),
            rs.getTimestamp(14) == null ? null : rs.getTimestamp(14).toInstant()
        );
    }

    private List<Map<String, Object>> diagnostics(String value) {
        if (value == null) return List.of();
        try {
            return json.readValue(
                value,
                new TypeReference<List<Map<String, Object>>>() {}
            );
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored diagnostics are unreadable",
                e
            );
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Diagnostics not serialisable", e);
        }
    }

    private static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }
}
