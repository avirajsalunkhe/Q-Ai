package com.qai.generation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.web.PageResponse;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.orchestration.JobService;
import com.qai.orchestration.ProjectJobService;
import com.qai.orchestration.ProjectJobService.ProjectJobView;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import com.qai.orchestration.api.WorkerProtocol.SubmitResult;
import com.qai.testcases.ModuleDirectory;
import com.qai.testcases.TestCaseModel;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseRules;
import com.qai.testcases.TestCaseStore;
import com.qai.testcases.TestCaseStore.Existing;
import com.qai.testcases.TestCaseStore.Write;
import com.qai.testcases.TestCaseStore.Written;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Test case generation for project members: start a run (job generation.test-cases on queue ai), list runs and
 * their per-draft results, approve or reject held drafts, and the project's generation policy.
 */
@Service
public class GenerationService {

    public static final String JOB_TYPE = "generation.test-cases";
    public static final String QUEUE = "ai";
    static final Set<String> AGENTS = Set.of(
        "ui-rendering-design",
        "ui-functionality-design",
        "api-test-design",
        "integration-test-design",
        "security-test-design",
        "accessibility-test-design",
        "visual-regression-design",
        "performance-test-design",
        "e2e-workflow-design"
    );

    /** contract: GenerationSources */
    public record Sources(
        Boolean exploration,
        UUID explorationJobId,
        String url,
        String prompt,
        List<UUID> requirementSourceIds,
        List<UUID> requirementIds,
        Boolean allRequirements,
        Boolean existingTestCases
    ) {}

    /** contract: GenerationRequest */
    public record Request(
        Sources sources,
        List<UUID> moduleIds,
        List<String> categories,
        List<String> scenarioTypes,
        List<String> agents,
        Boolean useAi,
        Integer maxCases,
        String provider,
        String model
    ) {}

    /** contract: GenerationTotals */
    public record Totals(
        int created,
        int updated,
        int unchanged,
        int duplicate,
        int proposed,
        int invalid
    ) {
        Totals plus(Totals o) {
            return new Totals(
                created + o.created,
                updated + o.updated,
                unchanged + o.unchanged,
                duplicate + o.duplicate,
                proposed + o.proposed,
                invalid + o.invalid
            );
        }

        static final Totals ZERO = new Totals(0, 0, 0, 0, 0, 0);
    }

    /** contract: GenerationRun */
    public record Run(
        UUID id,
        String state,
        Map<String, Object> input,
        Totals totals,
        Instant createdAt,
        Instant finishedAt,
        /** What the AI design agents actually did (job result "ai"); null until the worker reports it. */
        String ai
    ) {}

    /** contract: GenerationResult */
    public record ResultView(
        UUID id,
        UUID generationJobId,
        String status,
        String reasonCode,
        String agent,
        UUID moduleId,
        UUID testCaseId,
        String testCaseKey,
        UUID similarCaseId,
        Content content,
        String rejectionReason,
        Instant createdAt,
        Instant decidedAt
    ) {}

    /** contract: GenerationPolicy */
    public record Policy(
        boolean autoAccept,
        boolean approveHighRisk,
        boolean approveLowConfidence,
        boolean approveUnverified,
        int maxCasesPerRun,
        Instant updatedAt
    ) {
        static final Policy DEFAULT = new Policy(
            true,
            true,
            true,
            false,
            200,
            null
        );
    }

    public record Rejection(String reason) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final JobService jobs;
    private final ProjectJobService projectJobs;
    private final TestCaseStore store;
    private final ModuleDirectory modules;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final ObjectMapper json;
    private final Clock clock;

    public GenerationService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        JobService jobs,
        ProjectJobService projectJobs,
        TestCaseStore store,
        ModuleDirectory modules,
        ProjectEventLog events,
        AuditService audit,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.jobs = jobs;
        this.projectJobs = projectJobs;
        this.store = store;
        this.modules = modules;
        this.events = events;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    // --- runs ------------------------------------------------------------------------------------------------------

    @Transactional
    public ProjectJobView submit(
        UUID projectId,
        Request in,
        String idempotencyKey
    ) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.GENERATION_RUN
        );
        requireActive(projectId);
        Request r = validate(
            projectId,
            in == null
                ? new Request(
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null,
                      null
                  )
                : in
        );
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = json.convertValue(r, LinkedHashMap.class);
        payload.values().removeIf(v -> v == null);
        SubmitResult result = jobs.submit(
            new SubmitJobRequest(
                projectId,
                JOB_TYPE,
                QUEUE,
                payload,
                null,
                null,
                null
            ),
            idempotencyKey,
            Actor.user(user.userId())
        );
        if (result.created()) {
            Instant now = clock.instant();
            jdbc.update(
                "INSERT INTO generation_jobs (id, project_id, kind, input, created_at, updated_at) " +
                    "VALUES (:id, :p, 'TEST_CASES', CAST(:input AS JSON), :now, :now)",
                p(projectId)
                    .addValue("id", result.job().id().toString())
                    .addValue("input", write(payload))
                    .addValue("now", Timestamp.from(now))
            );
            events.append(
                EventDraft.of(
                    "generation.requested",
                    projectId,
                    EventStage.TEST_DESIGN,
                    EventSeverity.INFO,
                    "Test case generation requested" +
                        (Boolean.FALSE.equals(r.useAi())
                            ? " (evidence rules only)"
                            : "")
                ).withJob(result.job().id())
            );
        }
        return projectJobs.get(projectId, result.job().id());
    }

    private Request validate(UUID projectId, Request in) {
        Sources s =
            in.sources() == null
                ? new Sources(true, null, null, null, null, null, false, true)
                : in.sources();
        List<String> errors = new ArrayList<>();
        for (String c : list(in.categories()))
            if (!TestCaseModel.CATEGORIES.contains(c)) errors.add(
                "categories: unknown " + c
            );
        for (String c : list(in.scenarioTypes()))
            if (!TestCaseModel.SCENARIOS.contains(c)) errors.add(
                "scenarioTypes: unknown " + c
            );
        for (String a : list(in.agents()))
            if (!AGENTS.contains(a)) errors.add("agents: unknown " + a);
        if (
            in.maxCases() != null && (in.maxCases() < 1 || in.maxCases() > 1000)
        ) errors.add("maxCases: 1 to 1000");
        if (s.prompt() != null && s.prompt().length() > 8000) errors.add(
            "sources.prompt: at most 8000 characters"
        );
        if (s.url() != null && s.url().length() > 2048) errors.add(
            "sources.url: at most 2048 characters"
        );
        if (list(in.moduleIds()).size() > 100) errors.add(
            "moduleIds: at most 100"
        );
        for (UUID m : list(in.moduleIds()))
            if (!modules.exists(projectId, m)) errors.add(
                "moduleIds: unknown module " + m
            );
        if (
            s.explorationJobId() != null &&
            count(
                "SELECT COUNT(*) FROM exploration_jobs WHERE project_id = :p AND id = :id",
                projectId,
                s.explorationJobId()
            ) == 0
        ) {
            errors.add("sources.explorationJobId: unknown exploration");
        }
        for (UUID id : list(s.requirementSourceIds())) {
            if (
                count(
                    "SELECT COUNT(*) FROM requirement_sources WHERE project_id = :p AND id = :id",
                    projectId,
                    id
                ) == 0
            ) errors.add("sources.requirementSourceIds: unknown " + id);
        }
        for (UUID id : list(s.requirementIds())) {
            if (
                count(
                    "SELECT COUNT(*) FROM requirements WHERE project_id = :p AND id = :id",
                    projectId,
                    id
                ) == 0
            ) errors.add("sources.requirementIds: unknown " + id);
        }
        boolean anySource =
            !Boolean.FALSE.equals(s.exploration()) ||
            Boolean.TRUE.equals(s.allRequirements()) ||
            !list(s.requirementSourceIds()).isEmpty() ||
            !list(s.requirementIds()).isEmpty() ||
            (s.prompt() != null && !s.prompt().isBlank());
        if (!anySource) errors.add(
            "sources: choose at least one input (exploration evidence, requirements or a prompt)"
        );
        if (!errors.isEmpty()) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            String.join("; ", errors.subList(0, Math.min(10, errors.size())))
        );
        return new Request(
            s,
            in.moduleIds(),
            in.categories(),
            in.scenarioTypes(),
            in.agents(),
            in.useAi(),
            in.maxCases(),
            in.provider(),
            in.model()
        );
    }

    @Transactional(readOnly = true)
    public PageResponse<Run> runs(UUID projectId, Integer page, Integer size) {
        access.require(projectId, Permission.GENERATION_READ);
        int s =
            size == null || size < 1
                ? 20
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM generation_jobs WHERE project_id = :p AND kind = 'TEST_CASES'",
            p(projectId),
            Long.class
        );
        List<Run> items = jdbc.query(
            "SELECT g.id, j.state, CAST(g.input AS CHAR) input, CAST(g.summary AS CHAR) summary, g.created_at, j.finished_at, " +
                "JSON_UNQUOTE(JSON_EXTRACT(j.result, '$.ai')) ai " +
                "FROM generation_jobs g JOIN jobs j ON j.id = g.id WHERE g.project_id = :p AND g.kind = 'TEST_CASES' " +
                "ORDER BY g.created_at DESC LIMIT :limit OFFSET :offset",
            p(projectId)
                .addValue("limit", s)
                .addValue("offset", (long) pg * s),
            (rs, i) ->
                new Run(
                    UUID.fromString(rs.getString("id")),
                    rs.getString("state"),
                    read(rs.getString("input"), Map.class),
                    rs.getString("summary") == null
                        ? Totals.ZERO
                        : read(rs.getString("summary"), Totals.class),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("finished_at") == null
                        ? null
                        : rs.getTimestamp("finished_at").toInstant(),
                    rs.getString("ai")
                )
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public PageResponse<ResultView> results(
        UUID projectId,
        UUID jobId,
        String status,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.GENERATION_READ);
        int s =
            size == null || size < 1
                ? 50
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        MapSqlParameterSource p = p(projectId);
        StringBuilder where = new StringBuilder(" WHERE r.project_id = :p");
        if (jobId != null) {
            where.append(" AND r.generation_job_id = :job");
            p.addValue("job", jobId.toString());
        }
        if (status != null) {
            where.append(" AND r.status = :status");
            p.addValue("status", status);
        }
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM generation_results r" + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<ResultView> items = jdbc.query(
            RESULT +
                where +
                " ORDER BY r.created_at DESC, r.id LIMIT :limit OFFSET :offset",
            p,
            this::result
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    // --- held drafts -----------------------------------------------------------------------------------------------

    /** Accepts a held draft: creates the case, or applies the proposed update to the reviewed case it targets. */
    @Transactional
    public ResultView approve(UUID projectId, UUID resultId) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        requireActive(projectId);
        store.lock(projectId);
        ResultView r = result(projectId, resultId);
        if (!"PROPOSED".equals(r.status())) throw new QaiException(
            ErrorCode.CONFLICT,
            "Only PROPOSED results can be approved"
        );
        Content c = r.content();
        Write w = new Write(
            r.moduleId(),
            c,
            "GENERATED",
            user.userId().toString(),
            "Approved generated draft",
            r.generationJobId()
        );
        Written written;
        if (r.testCaseId() != null) {
            Existing e = store
                .find(projectId, r.testCaseId())
                .orElseThrow(() ->
                    QaiException.notFound("Test case", r.testCaseId())
                );
            written = store.update(projectId, e, w);
        } else {
            Existing same = store
                .findScenario(
                    projectId,
                    r.moduleId(),
                    TestCaseRules.fingerprint(c)
                )
                .orElse(null);
            if (same != null) throw new QaiException(
                ErrorCode.CONFLICT,
                "The scenario now exists as " +
                    same.key() +
                    "; reject this draft"
            );
            written = store.insert(projectId, w);
            store.flagSimilar(
                projectId,
                written.id(),
                store.similar(
                    projectId,
                    r.moduleId(),
                    c,
                    written.id(),
                    TestCaseRules.SIMILAR
                )
            );
        }
        decide(projectId, resultId, "ACCEPTED", null, written.id(), user);
        audit.record(
            Actor.user(user.userId()),
            "generation.result_approve",
            "generation_result",
            resultId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("testCase", written.key())
        );
        events.append(
            EventDraft.of(
                "generation.result_approved",
                projectId,
                EventStage.TEST_DESIGN,
                EventSeverity.INFO,
                "Generated draft approved as " + written.key()
            ).withJob(r.generationJobId())
        );
        return result(projectId, resultId);
    }

    @Transactional
    public ResultView reject(
        UUID projectId,
        UUID resultId,
        Rejection rejection
    ) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        ResultView r = result(projectId, resultId);
        if (!"PROPOSED".equals(r.status())) throw new QaiException(
            ErrorCode.CONFLICT,
            "Only PROPOSED results can be rejected"
        );
        String reason =
            rejection == null || rejection.reason() == null
                ? null
                : rejection.reason().strip();
        decide(
            projectId,
            resultId,
            "REJECTED",
            reason == null || reason.isEmpty()
                ? null
                : reason.substring(0, Math.min(2000, reason.length())),
            null,
            user
        );
        audit.record(
            Actor.user(user.userId()),
            "generation.result_reject",
            "generation_result",
            resultId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
        return result(projectId, resultId);
    }

    private void decide(
        UUID projectId,
        UUID resultId,
        String status,
        String reason,
        UUID target,
        QaiPrincipal user
    ) {
        jdbc.update(
            "UPDATE generation_results SET status = :s, rejection_reason = COALESCE(:reason, rejection_reason), " +
                "target_resource_id = COALESCE(:target, target_resource_id), decided_by = :by, decided_at = :now " +
                "WHERE project_id = :p AND id = :id AND status = 'PROPOSED'",
            p(projectId)
                .addValue("id", resultId.toString())
                .addValue("s", status)
                .addValue("reason", reason)
                .addValue("target", target == null ? null : target.toString())
                .addValue("by", user.userId().toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
    }

    ResultView result(UUID projectId, UUID resultId) {
        List<ResultView> found = jdbc.query(
            RESULT + " WHERE r.project_id = :p AND r.id = :id",
            p(projectId).addValue("id", resultId.toString()),
            this::result
        );
        if (found.isEmpty()) throw QaiException.notFound(
            "Generation result",
            resultId
        );
        return found.get(0);
    }

    private static final String RESULT =
        "SELECT r.id, r.generation_job_id, r.status, r.reason_code, r.agent, r.module_id, r.target_resource_id, c.case_key, " +
        "r.similar_case_id, CAST(r.content AS CHAR) content, r.rejection_reason, r.created_at, r.decided_at " +
        "FROM generation_results r LEFT JOIN test_cases c ON c.project_id = r.project_id AND c.id = r.target_resource_id";

    private ResultView result(ResultSet rs, int i) throws SQLException {
        return new ResultView(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("generation_job_id")),
            rs.getString("status"),
            rs.getString("reason_code"),
            rs.getString("agent"),
            RequirementService.uuid(rs.getString("module_id")),
            RequirementService.uuid(rs.getString("target_resource_id")),
            rs.getString("case_key"),
            RequirementService.uuid(rs.getString("similar_case_id")),
            read(rs.getString("content"), Content.class),
            rs.getString("rejection_reason"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("decided_at") == null
                ? null
                : rs.getTimestamp("decided_at").toInstant()
        );
    }

    // --- policy ----------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public Policy policy(UUID projectId) {
        access.require(projectId, Permission.GENERATION_READ);
        return policyOf(projectId);
    }

    Policy policyOf(UUID projectId) {
        List<Policy> found = jdbc.query(
            "SELECT auto_accept, approve_high_risk, approve_low_confidence, approve_unverified, max_cases_per_run, updated_at " +
                "FROM test_generation_policies WHERE project_id = :p",
            p(projectId),
            (rs, i) ->
                new Policy(
                    rs.getBoolean(1),
                    rs.getBoolean(2),
                    rs.getBoolean(3),
                    rs.getBoolean(4),
                    rs.getInt(5),
                    rs.getTimestamp(6).toInstant()
                )
        );
        return found.isEmpty() ? Policy.DEFAULT : found.get(0);
    }

    @Transactional
    public Policy updatePolicy(UUID projectId, Policy in) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.PROJECT_UPDATE
        );
        if (in.maxCasesPerRun() < 1 || in.maxCasesPerRun() > 1000) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "maxCasesPerRun: 1 to 1000"
            );
        }
        jdbc.update(
            "INSERT INTO test_generation_policies (project_id, auto_accept, approve_high_risk, approve_low_confidence, " +
                "approve_unverified, max_cases_per_run, updated_by, updated_at) VALUES (:p, :a, :h, :l, :u, :m, :by, :now) " +
                "ON DUPLICATE KEY UPDATE auto_accept = VALUES(auto_accept), approve_high_risk = VALUES(approve_high_risk), " +
                "approve_low_confidence = VALUES(approve_low_confidence), approve_unverified = VALUES(approve_unverified), " +
                "max_cases_per_run = VALUES(max_cases_per_run), updated_by = VALUES(updated_by), updated_at = VALUES(updated_at), " +
                "version = version + 1",
            p(projectId)
                .addValue("a", in.autoAccept())
                .addValue("h", in.approveHighRisk())
                .addValue("l", in.approveLowConfidence())
                .addValue("u", in.approveUnverified())
                .addValue("m", in.maxCasesPerRun())
                .addValue("by", user.userId().toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
        audit.record(
            Actor.user(user.userId()),
            "generation.policy_update",
            "project",
            projectId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of(
                "autoAccept",
                in.autoAccept(),
                "maxCasesPerRun",
                in.maxCasesPerRun()
            )
        );
        return policyOf(projectId);
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    private void requireActive(UUID projectId) {
        List<String> status = jdbc.queryForList(
            "SELECT status FROM projects WHERE id = :p",
            p(projectId),
            String.class
        );
        if (status.isEmpty()) throw QaiException.notFound("Project", projectId);
        if (!"ACTIVE".equals(status.get(0))) throw new QaiException(
            ErrorCode.PROJECT_ARCHIVED,
            "The project is archived"
        );
    }

    private long count(String sql, UUID projectId, UUID id) {
        Long n = jdbc.queryForObject(
            sql,
            p(projectId).addValue("id", id.toString()),
            Long.class
        );
        return n == null ? 0 : n;
    }

    private static <T> List<T> list(List<T> v) {
        return v == null ? List.of() : v;
    }

    String write(Object v) {
        try {
            return json.writeValueAsString(v);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    <T> T read(String raw, Class<?> type) {
        try {
            return (T) json.readValue(raw, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored generation data is unreadable",
                e
            );
        }
    }

    static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }
}
