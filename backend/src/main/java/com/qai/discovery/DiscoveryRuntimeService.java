package com.qai.discovery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.artifacts.storage.StorageArea;
import com.qai.artifacts.storage.StorageLocation;
import com.qai.artifacts.storage.StorageService;
import com.qai.artifacts.storage.StoredObject;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.credentials.AuthProfileService;
import com.qai.credentials.AuthProfileService.AuthProfileView;
import com.qai.credentials.CredentialService;
import com.qai.discovery.DiscoveryContracts.AuthInteraction;
import com.qai.discovery.DiscoveryContracts.AuthProfileContext;
import com.qai.discovery.DiscoveryContracts.DiscoveryContext;
import com.qai.discovery.DiscoveryContracts.EnvironmentContext;
import com.qai.discovery.DiscoveryContracts.EvidenceReceipt;
import com.qai.discovery.DiscoveryContracts.EvidenceUpload;
import com.qai.discovery.DiscoveryContracts.PageObservation;
import com.qai.discovery.DiscoveryContracts.ResolvedPage;
import com.qai.environments.EnvironmentService;
import com.qai.environments.EnvironmentViews.EnvironmentView;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Backend side of the exploration.discover worker protocol. Every method is bounded to one leased job: the caller
 * passes the job returned by {@link #requireLease}, and everything it reads or writes belongs to that job's project
 * and exploration. The worker never learns secrets it does not need (credentials are revealed separately, audited),
 * and everything it sends is re-validated and redacted here.
 */
@Service
public class DiscoveryRuntimeService {

    public static final String JOB_TYPE = "exploration.discover";
    public static final String QUEUE = "automation";
    static final Duration INTERACTION_TTL = Duration.ofMinutes(15);
    static final int MAX_SCREENSHOT_BYTES = 3_000_000;
    static final int MAX_TEXT_BYTES = 1_000_000;
    private static final Set<String> TEXT_TYPES = Set.of(
        "text/html",
        "text/yaml",
        "application/json",
        "text/plain"
    );

    private final JobService jobs;
    private final EnvironmentService environments;
    private final AuthProfileService authProfiles;
    private final CredentialService credentials;
    private final StorageService storage;
    private final KnowledgeGraphService graph;
    private final ChangeDetectionService changes;
    private final ProjectEventLog events;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public DiscoveryRuntimeService(
        JobService jobs,
        EnvironmentService environments,
        AuthProfileService authProfiles,
        CredentialService credentials,
        StorageService storage,
        KnowledgeGraphService graph,
        ChangeDetectionService changes,
        ProjectEventLog events,
        NamedParameterJdbcTemplate jdbc,
        ObjectMapper json,
        Clock clock
    ) {
        this.changes = changes;
        this.jobs = jobs;
        this.environments = environments;
        this.authProfiles = authProfiles;
        this.credentials = credentials;
        this.storage = storage;
        this.graph = graph;
        this.events = events;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /** The RUNNING exploration.discover job whose lease the worker holds; 409 LEASE_NOT_HELD otherwise. */
    public JobView requireLease(UUID jobId, String workerId) {
        JobView job;
        try {
            job = jobs.get(jobId);
        } catch (QaiException e) {
            throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        }
        boolean held =
            job.state() == JobState.RUNNING &&
            workerId != null &&
            workerId.equals(job.leaseOwner()) &&
            job.leaseExpiresAt() != null &&
            job.leaseExpiresAt().isAfter(clock.instant());
        if (!held || !JOB_TYPE.equals(job.type()) || job.projectId() == null) {
            throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        }
        return job;
    }

    /**
     * What this job may do. Validates the payload's environment and auth profile against the project, records the
     * exploration (idempotent) and decides mutation: only when requested and approved by the environment policy.
     */
    @Transactional
    public DiscoveryContext context(JobView job) {
        UUID projectId = job.projectId();
        Request r = request(job);
        if (!environments.exists(projectId, r.environmentId())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Environment not found in this project"
            );
        }
        EnvironmentView env = environments.get(projectId, r.environmentId());
        AuthProfileContext profile = null;
        if (r.authProfileId() != null) {
            AuthProfileView p = profile(projectId, r.authProfileId());
            if (
                p.environmentId() != null && !p.environmentId().equals(env.id())
            ) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "The auth profile belongs to another environment"
                );
            }
            profile = new AuthProfileContext(
                p.id(),
                p.name(),
                p.kind(),
                p.appRole(),
                p.loginUrl(),
                p.credentialId(),
                p.requiresInteraction(),
                p.settings() == null ? Map.of() : p.settings()
            );
        }
        boolean mutation =
            "MUTATION".equals(r.mode()) &&
            environments.mutationAllowed(projectId, env.id());
        List<String> deny = new ArrayList<>();
        if (
            env.executionRestrictions() != null &&
            env.executionRestrictions().blockedPaths() != null
        ) {
            for (String path : env.executionRestrictions().blockedPaths()) {
                if (path != null && !path.isBlank() && deny.size() < 100) {
                    deny.add(
                        path.trim().length() > 100
                            ? path.trim().substring(0, 100)
                            : path.trim()
                    );
                }
            }
        }
        ensureExploration(job, r);
        return new DiscoveryContext(
            job.id(),
            projectId,
            new EnvironmentContext(
                env.id(),
                env.name(),
                env.kind(),
                env.baseUrl()
            ),
            mutation,
            deny,
            profile
        );
    }

    /**
     * Stores one piece of evidence: verifies its hash, re-redacts text, stores it once per exploration and content
     * (stable id per content hash) and returns the evidence id.
     */
    @Transactional
    public EvidenceReceipt storeEvidence(JobView job, EvidenceUpload upload) {
        UUID projectId = job.projectId();
        ensureExploration(job, request(job));
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(upload.contentBase64());
        } catch (IllegalArgumentException e) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Evidence content is not valid base64"
            );
        }
        boolean screenshot = "SCREENSHOT".equals(upload.kind());
        if (screenshot != "image/png".equals(upload.contentType())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Screenshots must be PNG; other evidence must be text"
            );
        }
        if (
            bytes.length > (screenshot ? MAX_SCREENSHOT_BYTES : MAX_TEXT_BYTES)
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Evidence is too large"
            );
        }
        if (!RouteKeys.sha256Bytes(bytes).equals(upload.sha256())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Evidence hash does not match its content"
            );
        }
        if (TEXT_TYPES.contains(upload.contentType())) {
            String text = new String(bytes, StandardCharsets.UTF_8);
            String redacted = EvidenceRedactor.redact(text);
            if (!redacted.equals(text)) {
                bytes = redacted.getBytes(StandardCharsets.UTF_8);
            }
        }
        String sha = RouteKeys.sha256Bytes(bytes);
        MapSqlParameterSource key = new MapSqlParameterSource()
            .addValue("p", projectId.toString())
            .addValue("x", job.id().toString())
            .addValue("kind", upload.kind())
            .addValue("sha", sha);
        List<String> existing = jdbc.queryForList(
            "SELECT id FROM exploration_evidence WHERE project_id = :p AND exploration_job_id = :x AND kind = :kind " +
                "AND content_sha256 = :sha",
            key,
            String.class
        );
        if (!existing.isEmpty()) {
            return new EvidenceReceipt(
                UUID.fromString(existing.get(0)),
                sha,
                true
            );
        }
        String storageKey =
            "explorations/" +
            job.id() +
            "/" +
            upload.kind().toLowerCase(Locale.ROOT) +
            "/" +
            sha +
            extension(upload.contentType());
        StorageLocation location = StorageLocation.of(
            projectId,
            StorageArea.EVIDENCE,
            storageKey
        );
        StoredObject stored = storage.write(
            location,
            new ByteArrayInputStream(bytes),
            bytes.length,
            true
        );
        Instant now = clock.instant();
        UUID artifactId = Ids.newId();
        jdbc.update(
            "INSERT INTO artifacts (id, project_id, job_id, kind, storage_area, storage_key, content_type, size_bytes, sha256, " +
                "created_at, retention_until) VALUES (:id, :p, :job, :kind, 'EVIDENCE', :key, :ct, :size, :sha, :now, NULL) " +
                "ON DUPLICATE KEY UPDATE size_bytes = VALUES(size_bytes)",
            new MapSqlParameterSource()
                .addValue("id", artifactId.toString())
                .addValue("p", projectId.toString())
                .addValue("job", job.id().toString())
                .addValue("kind", artifactKind(upload.kind()))
                .addValue("key", storageKey)
                .addValue("ct", upload.contentType())
                .addValue("size", stored.sizeBytes())
                .addValue("sha", sha)
                .addValue("now", Timestamp.from(now))
        );
        String artifact = jdbc.queryForObject(
            "SELECT id FROM artifacts WHERE project_id = :p AND storage_area = 'EVIDENCE' AND storage_key = :key",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("key", storageKey),
            String.class
        );
        UUID evidenceId = Ids.newId();
        jdbc.update(
            "INSERT INTO exploration_evidence (id, project_id, exploration_job_id, page_id, artifact_id, kind, summary, " +
                "content_sha256, captured_at, correlation_id) VALUES (:id, :p, :x, NULL, :artifact, :kind, :summary, :sha, :now, :corr)",
            key
                .addValue("id", evidenceId.toString())
                .addValue("artifact", artifact)
                .addValue(
                    "summary",
                    truncate(EvidenceRedactor.redact(upload.summary()), 2000)
                )
                .addValue("now", Timestamp.from(now))
                .addValue("corr", job.correlationId())
        );
        return new EvidenceReceipt(evidenceId, sha, false);
    }

    /** Resolves page observations into the knowledge graph. */
    public List<ResolvedPage> recordPages(
        JobView job,
        List<PageObservation> pages
    ) {
        Request r = request(job);
        Instant started = ensureExploration(job, r);
        String appRole = "";
        if (r.authProfileId() != null) {
            AuthProfileView p = profile(job.projectId(), r.authProfileId());
            appRole =
                p.appRole() == null || p.appRole().isBlank()
                    ? p.name()
                    : p.appRole();
        }
        KnowledgeGraphService.Scope scope = new KnowledgeGraphService.Scope(
            job.projectId(),
            r.environmentId(),
            job.id(),
            started,
            appRole,
            r.authProfileId(),
            r.moduleName(),
            RouteKeys.routeKey(
                RouteKeys.canonicalUrl(r.url()) == null
                    ? r.url()
                    : RouteKeys.canonicalUrl(r.url())
            )
        );
        return graph.resolve(scope, pages);
    }

    /**
     * Asks a person to complete the sign-in in the headed browser the worker opened. Idempotent per job: a PENDING
     * request is returned again. The worker polls {@link #interaction}; a person resolves it in the UI.
     */
    @Transactional
    public AuthInteraction requestInteraction(JobView job, String reason) {
        Request r = request(job);
        if (r.authProfileId() == null) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Manual sign-in needs an auth profile"
            );
        }
        AuthProfileView profile = profile(job.projectId(), r.authProfileId());
        List<AuthInteraction> pending = interactions(
            job.projectId(),
            job.id(),
            "PENDING"
        );
        if (
            !pending.isEmpty() &&
            pending.get(0).expiresAt().isAfter(clock.instant())
        ) {
            return pending.get(0);
        }
        Instant now = clock.instant();
        UUID id = Ids.newId();
        String why = truncate(
            EvidenceRedactor.redact(
                reason == null || reason.isBlank()
                    ? "The application needs an interactive sign-in"
                    : reason
            ),
            500
        );
        jdbc.update(
            "INSERT INTO auth_interactions (id, project_id, job_id, auth_profile_id, status, reason, requested_at, expires_at) " +
                "VALUES (:id, :p, :job, :profile, 'PENDING', :reason, :now, :exp)",
            new MapSqlParameterSource()
                .addValue("id", id.toString())
                .addValue("p", job.projectId().toString())
                .addValue("job", job.id().toString())
                .addValue("profile", profile.id().toString())
                .addValue("reason", why)
                .addValue("now", Timestamp.from(now))
                .addValue("exp", Timestamp.from(now.plus(INTERACTION_TTL)))
        );
        events.append(
            EventDraft.of(
                "auth.interaction_required",
                job.projectId(),
                EventStage.EXPLORATION,
                EventSeverity.WARN,
                "Sign-in required for auth profile " +
                    profile.name() +
                    ": complete it in the browser window opened on the " +
                    "automation worker, then confirm in Q-AI (" +
                    why +
                    ")"
            )
                .withJob(job.id())
                .withMetadata(
                    Map.of(
                        "interactionId",
                        id.toString(),
                        "authProfileId",
                        profile.id().toString()
                    )
                )
        );
        return interactions(job.projectId(), job.id(), null)
            .stream()
            .filter(i -> i.id().equals(id))
            .findFirst()
            .orElseThrow();
    }

    /** Current state of an interaction of this job (a PENDING one past its deadline becomes EXPIRED). */
    @Transactional
    public AuthInteraction interaction(JobView job, UUID interactionId) {
        expireStale(job.projectId(), job.id());
        return interactions(job.projectId(), job.id(), null)
            .stream()
            .filter(i -> i.id().equals(interactionId))
            .findFirst()
            .orElseThrow(() ->
                QaiException.notFound("Auth interaction", interactionId)
            );
    }

    /**
     * Stores the session captured after a person completed the sign-in of this job's interaction. Without a
     * COMPLETED interaction nothing is stored: only human-authorized sessions are persisted.
     */
    @Transactional
    public UUID storeSession(JobView job, String storageState) {
        Request r = request(job);
        if (r.authProfileId() == null) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "No auth profile on this exploration"
            );
        }
        List<Map<String, Object>> done = jdbc.queryForList(
            "SELECT completed_by FROM auth_interactions WHERE project_id = :p AND job_id = :job AND status = 'COMPLETED' " +
                "ORDER BY completed_at DESC LIMIT 1",
            new MapSqlParameterSource()
                .addValue("p", job.projectId().toString())
                .addValue("job", job.id().toString())
        );
        if (done.isEmpty()) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "A session is only stored after a person completed the sign-in for this exploration"
            );
        }
        Object by = done.get(0).get("completed_by");
        UUID credentialId = credentials.storeSessionForJob(
            job.projectId(),
            r.authProfileId(),
            job.id(),
            job.leaseOwner(),
            by == null ? null : UUID.fromString(by.toString()),
            storageState
        );
        events.append(
            EventDraft.of(
                "auth.session_stored",
                job.projectId(),
                EventStage.EXPLORATION,
                EventSeverity.INFO,
                "Signed-in session stored encrypted in the credential vault for reuse"
            )
                .withJob(job.id())
                .withMetadata(Map.of("credentialId", credentialId.toString()))
        );
        return credentialId;
    }

    /** Records the final statistics of the exploration (the full report is the job result). */
    @Transactional
    public void complete(JobView job, Map<String, Object> stats) {
        ensureExploration(job, request(job));
        jdbc.update(
            "UPDATE exploration_jobs SET stats = CAST(:stats AS JSON), updated_at = :now WHERE project_id = :p AND id = :id",
            new MapSqlParameterSource()
                .addValue("stats", toJson(stats))
                .addValue("now", Timestamp.from(clock.instant()))
                .addValue("p", job.projectId().toString())
                .addValue("id", job.id().toString())
        );
        // Freeze what this exploration observed; it is compared with the previous one once its job has ended.
        changes.snapshot(job.projectId(), job.id());
    }

    // --- interactions (shared with DiscoveryService) --------------------------------------------------------------

    List<AuthInteraction> interactions(
        UUID projectId,
        UUID jobId,
        String status
    ) {
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("p", projectId.toString())
            .addValue("job", jobId.toString())
            .addValue("status", status);
        return jdbc.query(
            "SELECT i.id, i.job_id, i.auth_profile_id, a.name, i.status, i.reason, i.requested_at, i.expires_at, i.completed_at " +
                "FROM auth_interactions i JOIN auth_profiles a ON a.project_id = i.project_id AND a.id = i.auth_profile_id " +
                "WHERE i.project_id = :p AND i.job_id = :job AND (:status IS NULL OR i.status = :status) " +
                "ORDER BY i.requested_at DESC LIMIT 20",
            p,
            (rs, n) ->
                new AuthInteraction(
                    UUID.fromString(rs.getString("id")),
                    UUID.fromString(rs.getString("job_id")),
                    UUID.fromString(rs.getString("auth_profile_id")),
                    rs.getString("name"),
                    rs.getString("status"),
                    rs.getString("reason"),
                    rs.getTimestamp("requested_at").toInstant(),
                    rs.getTimestamp("expires_at").toInstant(),
                    rs.getTimestamp("completed_at") == null
                        ? null
                        : rs.getTimestamp("completed_at").toInstant()
                )
        );
    }

    void expireStale(UUID projectId, UUID jobId) {
        jdbc.update(
            "UPDATE auth_interactions SET status = 'EXPIRED' WHERE project_id = :p AND job_id = :job AND status = 'PENDING' " +
                "AND expires_at < :now",
            new MapSqlParameterSource()
                .addValue("p", projectId.toString())
                .addValue("job", jobId.toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
    }

    // --- internals ----------------------------------------------------------------------------------------------

    /** The validated parts of the job payload the backend relies on. */
    record Request(
        UUID environmentId,
        String url,
        UUID authProfileId,
        String moduleName,
        String mode,
        UUID parentJobId
    ) {}

    Request request(JobView job) {
        Map<String, Object> payload =
            job.payload() == null ? Map.of() : job.payload();
        UUID env = uuid(payload.get("environmentId"));
        Object url = payload.get("url");
        if (
            env == null ||
            !(url instanceof String s) ||
            !s.matches("^https?://.+") ||
            s.length() > 2048
        ) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Discovery payload needs environmentId and an http(s) url"
            );
        }
        Object module = payload.get("moduleName");
        Object mode = payload.get("mode");
        return new Request(
            env,
            s,
            uuid(payload.get("authProfileId")),
            module instanceof String m && !m.isBlank()
                ? truncate(m, 200)
                : null,
            mode instanceof String md ? md : "READ_ONLY",
            uuid(payload.get("parentJobId"))
        );
    }

    private AuthProfileView profile(UUID projectId, UUID profileId) {
        try {
            return authProfiles.get(projectId, profileId);
        } catch (QaiException e) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Auth profile not found in this project"
            );
        }
    }

    /** Records the exploration for a just-submitted job (idempotent). */
    void ensureExploration(JobView job) {
        ensureExploration(job, request(job));
    }

    /** Creates the exploration_jobs row on first use (child jobs of AI explorations have none yet); returns its start. */
    private Instant ensureExploration(JobView job, Request r) {
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("engine", JOB_TYPE);
        if (r.moduleName() != null) scope.put("moduleName", r.moduleName());
        scope.put("mode", r.mode());
        Timestamp now = Timestamp.from(clock.instant());
        jdbc.update(
            "INSERT INTO exploration_jobs (id, project_id, environment_id, parent_job_id, auth_profile_id, start_url, scope, stats, " +
                "created_at, updated_at) VALUES (:id, :p, :env, :parent, :profile, :url, CAST(:scope AS JSON), NULL, :now, :now) " +
                "ON DUPLICATE KEY UPDATE updated_at = updated_at",
            new MapSqlParameterSource()
                .addValue("id", job.id().toString())
                .addValue("p", job.projectId().toString())
                .addValue("env", r.environmentId().toString())
                .addValue(
                    "parent",
                    r.parentJobId() == null ? null : r.parentJobId().toString()
                )
                .addValue(
                    "profile",
                    r.authProfileId() == null
                        ? null
                        : r.authProfileId().toString()
                )
                .addValue("url", r.url())
                .addValue("scope", toJson(scope))
                .addValue("now", now)
        );
        Timestamp created = jdbc.queryForObject(
            "SELECT created_at FROM exploration_jobs WHERE project_id = :p AND id = :id",
            new MapSqlParameterSource()
                .addValue("p", job.projectId().toString())
                .addValue("id", job.id().toString()),
            Timestamp.class
        );
        return created == null ? clock.instant() : created.toInstant();
    }

    private static String artifactKind(String evidenceKind) {
        return switch (evidenceKind) {
            case "SCREENSHOT" -> "SCREENSHOT";
            case "DOM_SNAPSHOT" -> "DOM_SNAPSHOT";
            case "NETWORK_LOG", "CONSOLE_LOG" -> "LOG";
            default -> "OTHER";
        };
    }

    private static String extension(String contentType) {
        return switch (contentType) {
            case "image/png" -> ".png";
            case "text/html" -> ".html";
            case "text/yaml" -> ".yaml";
            case "application/json" -> ".json";
            default -> ".txt";
        };
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Cannot serialize discovery value",
                e
            );
        }
    }

    private static UUID uuid(Object value) {
        if (!(value instanceof String s)) {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
