package com.qai.testrepository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageKey;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.testrepository.PublicationService.Head;
import com.qai.testrepository.PublicationService.Plan;
import com.qai.testrepository.PublicationService.PlanFile;
import java.io.IOException;
import java.io.InputStream;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Repository reconciliation: compares the published tree on disk, the database (active scripts), the head
 * publication's plan and manifest, and the immutable file versions. A CHECK only reports. A REPAIR never deletes:
 * changed and unknown files are moved to quarantine, missing versions are recovered from disk only when the file
 * there still has the recorded hash, and the tree is rebuilt from the trusted head version. Database differences are
 * reported as conflicts for a person to resolve; history is never rewritten.
 */
@Service
public class RepositoryReconciliationService {

    static final int MAX_LISTED = 5_000;
    private static final List<String> IGNORED = List.of(
        PublicationService.TREE + "/node_modules/",
        PublicationService.TREE + "/test-results/",
        PublicationService.TREE + "/playwright-report/"
    );

    public record Finding(
        String kind,
        String path,
        String detail,
        String action
    ) {}

    public record Reconciliation(
        UUID id,
        int publicationNumber,
        String mode,
        String state,
        Map<String, Integer> counts,
        List<Finding> findings,
        String requestedBy,
        Instant createdAt
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final PublicationService publications;
    private final StorageService storage;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    public RepositoryReconciliationService(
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
        this.tx = new TransactionTemplate(transactions);
        this.json = json;
        this.clock = clock;
    }

    public Reconciliation reconcile(UUID projectId, boolean repair) {
        QaiPrincipal user = access.require(
            projectId,
            repair ? Permission.SCRIPT_EDIT : Permission.SCRIPT_READ
        );
        return run(
            projectId,
            repair,
            Actor.user(user.userId()),
            user.userId().toString()
        );
    }

    /** Scheduled check by maintenance (callers check access). */
    public Reconciliation reconcileSystem(
        UUID projectId,
        boolean repair,
        String actor
    ) {
        return run(projectId, repair, Actor.system(actor), actor);
    }

    public List<Reconciliation> history(UUID projectId, int limit) {
        access.require(projectId, Permission.SCRIPT_READ);
        return jdbc.query(
            "SELECT id, publication_number, mode, state, CAST(counts AS CHAR) counts, CAST(findings AS CHAR) findings, requested_by, " +
                "created_at FROM repository_reconciliations WHERE project_id = :p ORDER BY created_at DESC LIMIT :limit",
            p(projectId).addValue("limit", Math.max(1, Math.min(limit, 100))),
            this::row
        );
    }

    // --- internals ----------------------------------------------------------------------------------------------

    private Reconciliation run(
        UUID projectId,
        boolean repair,
        Actor actor,
        String requestedBy
    ) {
        Head head = publications.head(projectId);
        UUID id = Ids.newId();
        List<Finding> findings = new ArrayList<>();
        String state;
        Long inFlight = jdbc.queryForObject(
            "SELECT COUNT(*) FROM repository_publications WHERE project_id = :p AND state = 'PREPARED'",
            p(projectId),
            Long.class
        );
        if (inFlight != null && inFlight > 0) {
            findings.add(
                new Finding(
                    "PUBLICATION_IN_PROGRESS",
                    null,
                    "A publication is in progress; retry when it ends",
                    "NONE"
                )
            );
            state = "CONFLICTS";
        } else if (head.number() == 0) {
            state = "CONSISTENT";
        } else {
            Plan plan = publications
                .committedPlan(projectId, head.number())
                .orElseThrow(() ->
                    new QaiException(
                        ErrorCode.CONFLICT,
                        "Repository version " +
                            head.number() +
                            " has no committed plan"
                    )
                );
            state = inspectAndRepair(
                projectId,
                head,
                plan,
                repair,
                id,
                findings
            );
        }
        Map<String, Integer> counts = new TreeMap<>();
        for (Finding f : findings) counts.merge(f.kind(), 1, Integer::sum);
        Instant now = clock.instant();
        // The record, its audit entry and its event are written together.
        tx.executeWithoutResult(status -> {
            jdbc.update(
                "INSERT INTO repository_reconciliations (id, project_id, publication_number, mode, state, counts, findings, requested_by, " +
                    "created_at) VALUES (:id, :p, :n, :mode, :state, CAST(:counts AS JSON), CAST(:findings AS JSON), :by, :now)",
                p(projectId)
                    .addValue("id", id.toString())
                    .addValue("n", head.number())
                    .addValue("mode", repair ? "REPAIR" : "CHECK")
                    .addValue("state", state)
                    .addValue("counts", write(counts))
                    .addValue(
                        "findings",
                        write(
                            findings.size() > 500
                                ? findings.subList(0, 500)
                                : findings
                        )
                    )
                    .addValue("by", requestedBy)
                    .addValue("now", Timestamp.from(now))
            );
            if (!findings.isEmpty() || repair) {
                audit.record(
                    actor,
                    repair
                        ? "repository.reconcile_repair"
                        : "repository.reconcile_check",
                    "repository",
                    projectId.toString(),
                    projectId,
                    AuditService.Outcome.SUCCESS,
                    Map.of(
                        "reconciliationId",
                        id.toString(),
                        "state",
                        state,
                        "counts",
                        counts
                    )
                );
                events.append(
                    EventDraft.of(
                        "repository.reconciled",
                        projectId,
                        EventStage.PUBLICATION,
                        "CONSISTENT".equals(state) || "REPAIRED".equals(state)
                            ? EventSeverity.INFO
                            : EventSeverity.WARN,
                        switch (state) {
                            case "CONSISTENT" -> "Repository version " +
                                head.number() +
                                " is consistent";
                            case "REPAIRED" -> "Repository repaired from version " +
                                head.number() +
                                ": " +
                                counts;
                            case "CONFLICTS" -> "Repository reconciliation needs a person: " +
                                counts;
                            default -> "Repository inconsistencies found: " +
                                counts;
                        }
                    ).withMetadata(
                        Map.of("reconciliationId", id.toString(), "state", state)
                    )
                );
            }
        });
        return new Reconciliation(
            id,
            head.number(),
            repair ? "REPAIR" : "CHECK",
            state,
            counts,
            findings,
            requestedBy,
            now
        );
    }

    private String inspectAndRepair(
        UUID projectId,
        Head head,
        Plan plan,
        boolean repair,
        UUID id,
        List<Finding> findings
    ) {
        Map<String, PlanFile> byPath = new LinkedHashMap<>();
        for (PlanFile f : plan.files()) byPath.put(f.path(), f);

        // 1. Files on disk against the plan.
        Map<String, String> onDisk = new HashMap<>();
        for (StorageKey key : storage.list(
            projectId,
            StorageArea.REPOSITORIES,
            StorageKey.of(PublicationService.TREE),
            MAX_LISTED
        )) {
            String full = key.value();
            if (IGNORED.stream().anyMatch(full::startsWith)) continue;
            String path = full.substring(PublicationService.TREE.length() + 1);
            if (ScriptPaths.MANIFEST.equals(path)) continue;
            onDisk.put(path, hash(tree(projectId, path)).orElse(null));
        }
        List<String> toQuarantine = new ArrayList<>();
        for (PlanFile f : plan.files()) {
            String sha = onDisk.get(f.path());
            if (!onDisk.containsKey(f.path())) findings.add(
                new Finding(
                    "MISSING_FILE",
                    f.path(),
                    "Published file is missing from the repository folder",
                    repair ? "RESTORED" : "NONE"
                )
            );
            else if (!f.sha256().equals(sha)) {
                findings.add(
                    new Finding(
                        "MODIFIED_FILE",
                        f.path(),
                        "Content differs from version " +
                            f.version() +
                            " (changed outside Q-AI)",
                        repair ? "QUARANTINED_AND_RESTORED" : "NONE"
                    )
                );
                toQuarantine.add(f.path());
            }
        }
        for (String path : onDisk.keySet()) {
            if (byPath.containsKey(path)) continue;
            findings.add(
                new Finding(
                    "ORPHANED_FILE",
                    path,
                    "File is not part of the published version",
                    repair ? "QUARANTINED" : "NONE"
                )
            );
            toQuarantine.add(path);
        }

        // 2. Manifest on disk against the head.
        Optional<String> manifest = hash(tree(projectId, ScriptPaths.MANIFEST));
        if (
            manifest.isEmpty() || !manifest.get().equals(head.manifestSha256())
        ) findings.add(
            new Finding(
                "MANIFEST_MISMATCH",
                ScriptPaths.MANIFEST,
                manifest.isEmpty()
                    ? "Manifest is missing"
                    : "Manifest does not match version " + head.number(),
                repair ? "RESTORED" : "NONE"
            )
        );

        // 3. Immutable versions: each planned file needs a stored blob with its hash.
        List<PlanFile> unrecoverable = new ArrayList<>();
        for (PlanFile f : plan.files()) {
            if (blobValid(projectId, f.sha256())) continue;
            boolean diskValid = f.sha256().equals(onDisk.get(f.path()));
            if (diskValid && repair) {
                try (
                    InputStream in = storage
                        .read(tree(projectId, f.path()))
                        .orElseThrow()
                ) {
                    publications.storeBlob(
                        projectId,
                        in.readNBytes(
                            (int) PublicationService.MAX_FILE_BYTES + 1
                        )
                    );
                } catch (IOException e) {
                    throw new QaiException(
                        ErrorCode.STORAGE_FAILURE,
                        "Cannot read " + f.path(),
                        e
                    );
                }
            }
            if (!diskValid) unrecoverable.add(f);
            findings.add(
                new Finding(
                    "INVALID_VERSION",
                    f.path(),
                    "Stored version " +
                        f.version() +
                        " is missing or does not match its hash",
                    diskValid
                        ? repair
                            ? "RECOVERED_FROM_VALIDATED_FILE"
                            : "NONE"
                        : "CONFLICT"
                )
            );
        }

        // 4. Database (active scripts) against the plan: reported, never rewritten automatically.
        Map<String, String> active = new HashMap<>();
        jdbc.query(
            "SELECT script_path, content_sha256 FROM test_scripts WHERE project_id = :p AND status = 'ACTIVE'",
            p(projectId),
            rs -> {
                active.put(rs.getString(1), rs.getString(2));
            }
        );
        for (PlanFile f : plan.files()) {
            if (ScriptPaths.MANIFEST.equals(f.path())) continue;
            String sha = active.get(f.path());
            if (sha == null) findings.add(
                new Finding(
                    "DATABASE_MISMATCH",
                    f.path(),
                    "Published file has no active script record",
                    "CONFLICT"
                )
            );
            else if (!sha.equals(f.sha256())) findings.add(
                new Finding(
                    "DATABASE_MISMATCH",
                    f.path(),
                    "Script record hash differs from version " + head.number(),
                    "CONFLICT"
                )
            );
        }
        for (String path : active.keySet())
            if (!byPath.containsKey(path) && !ScriptPaths.MANIFEST.equals(path)) findings.add(
                new Finding(
                    "DATABASE_MISMATCH",
                    path,
                    "Active script record is not part of version " +
                        head.number(),
                    "CONFLICT"
                )
            );

        if (findings.isEmpty()) return "CONSISTENT";
        if (!repair) return "INCONSISTENT";
        boolean conflicts = findings
            .stream()
            .anyMatch(f -> "CONFLICT".equals(f.action()));
        // Move what differs out of the way (never delete), then rebuild from the trusted version when possible.
        String reason = "reconcile-" + id;
        for (String path : toQuarantine) {
            StorageLocation at = tree(projectId, path);
            if (storage.exists(at)) storage.quarantine(at, reason);
        }
        if (unrecoverable.isEmpty()) publications.rebuildTree(projectId);
        return conflicts ? "CONFLICTS" : "REPAIRED";
    }

    private boolean blobValid(UUID projectId, String sha) {
        try {
            return publications.readBlob(projectId, sha).isPresent();
        } catch (QaiException e) {
            if (e.code() == ErrorCode.STORAGE_FAILURE) return false;
            throw e;
        }
    }

    private Optional<String> hash(StorageLocation location) {
        Optional<InputStream> in = storage.read(location);
        if (in.isEmpty()) return Optional.empty();
        try (InputStream stream = in.get()) {
            return Optional.of(
                PublicationService.sha256(stream.readAllBytes())
            );
        } catch (IOException e) {
            throw new QaiException(
                ErrorCode.STORAGE_FAILURE,
                "Cannot read a repository file",
                e
            );
        }
    }

    private static StorageLocation tree(UUID projectId, String path) {
        return StorageLocation.of(
            projectId,
            StorageArea.REPOSITORIES,
            PublicationService.TREE + "/" + path
        );
    }

    private Reconciliation row(ResultSet rs, int n) throws SQLException {
        return new Reconciliation(
            UUID.fromString(rs.getString("id")),
            rs.getInt("publication_number"),
            rs.getString("mode"),
            rs.getString("state"),
            read(
                rs.getString("counts"),
                new TypeReference<Map<String, Integer>>() {}
            ),
            read(
                rs.getString("findings"),
                new TypeReference<List<Finding>>() {}
            ),
            rs.getString("requested_by"),
            rs.getTimestamp("created_at").toInstant()
        );
    }

    private <T> T read(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored reconciliation is unreadable",
                e
            );
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Reconciliation is not serialisable",
                e
            );
        }
    }

    private static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }
}
