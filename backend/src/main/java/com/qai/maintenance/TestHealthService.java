package com.qai.maintenance;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.qai.execution.ExecutionSelector.Selection;
import com.qai.execution.ExecutionService;
import com.qai.execution.ExecutionStore;
import com.qai.execution.ExecutionStore.Config;
import com.qai.maintenance.MaintenanceService.Policy;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.WorkerProtocol.SubmitJobRequest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Test health after each finished run: flaky history per test and browser target, rule-based failure analysis
 * (with optional AI analysis through the {@code failure-analysis} agent), and locator repair proposals for failures
 * that point at a stale element. Quarantine, investigation and restoration are decisions of a person; nothing is
 * disabled automatically and quarantined tests keep running and reporting.
 */
@Service
public class TestHealthService {

    private static final Logger log = LoggerFactory.getLogger(
        TestHealthService.class
    );
    private static final Set<String> FINISHED = Set.of(
        "COMPLETED",
        "PARTIALLY_COMPLETED",
        "FAILED",
        "CANCELLED"
    );
    private static final Set<String> ANALYSED = Set.of(
        "FAILED",
        "TIMED_OUT",
        "INTERRUPTED",
        "FLAKY"
    );
    private static final Set<String> COUNTED = Set.of(
        "PASSED",
        "FLAKY",
        "FAILED",
        "TIMED_OUT",
        "INTERRUPTED"
    );

    public record FlakyTest(
        String testKey,
        UUID testCaseId,
        String path,
        String title,
        String projectName,
        String state,
        int runsObserved,
        int flakyRuns,
        int failedRuns,
        int consecutivePasses,
        List<String> recent,
        boolean restorable,
        Instant lastFlakyAt,
        Instant quarantinedAt,
        String quarantinedBy,
        String reason,
        String notes,
        Instant updatedAt
    ) {}

    public record Analysis(
        UUID id,
        UUID runId,
        UUID executionTestId,
        UUID testCaseId,
        String testKey,
        String title,
        String source,
        String category,
        String confidence,
        String basis,
        String summary,
        String suggestedAction,
        List<Map<String, String>> evidence,
        String review,
        String reviewedBy,
        Instant createdAt
    ) {}

    public record AiRequest(
        UUID id,
        UUID runId,
        UUID jobId,
        String state,
        String error,
        Instant createdAt
    ) {}

    public record Decision(String state, String reason, String notes) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final MaintenanceService maintenance;
    private final ExecutionService executions;
    private final ExecutionStore executionStore;
    private final JobService jobs;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;

    public TestHealthService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        MaintenanceService maintenance,
        ExecutionService executions,
        ExecutionStore executionStore,
        JobService jobs,
        ProjectEventLog events,
        AuditService audit,
        ObjectMapper json,
        Clock clock,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.maintenance = maintenance;
        this.executions = executions;
        this.executionStore = executionStore;
        this.jobs = jobs;
        this.events = events;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
        this.tx = new TransactionTemplate(transactions);
    }

    // --- run processing ---------------------------------------------------------------------------------------

    /** Finished runs not processed yet (oldest first, last 14 days). */
    public int processRuns() {
        List<Map<String, Object>> runs = jdbc.queryForList(
            "SELECT r.project_id, r.id FROM execution_runs r LEFT JOIN maintenance_processed_runs m ON m.run_id = r.id " +
                "WHERE m.run_id IS NULL AND r.state IN (:finished) AND r.finished_at IS NOT NULL AND r.finished_at > :since " +
                "ORDER BY r.finished_at LIMIT 20",
            new MapSqlParameterSource()
                .addValue("finished", FINISHED)
                .addValue(
                    "since",
                    Timestamp.from(
                        clock.instant().minusSeconds(14L * 24 * 3600)
                    )
                )
        );
        int n = 0;
        for (Map<String, Object> r : runs) {
            UUID projectId = UUID.fromString(r.get("project_id").toString());
            UUID runId = UUID.fromString(r.get("id").toString());
            try {
                if (processRun(projectId, runId)) n++;
            } catch (RuntimeException e) {
                log.warn(
                    "Test health processing of run {} failed: {}",
                    runId,
                    e.getMessage()
                );
            }
        }
        return n;
    }

    /** Folds one finished run into flaky history and analyses its failures (idempotent). */
    public boolean processRun(UUID projectId, UUID runId) {
        List<UUID> locatorFailures = new ArrayList<>();
        List<UUID> locatorTests = new ArrayList<>();
        Boolean done = tx.execute(s -> {
            int claimed = jdbc.update(
                "INSERT IGNORE INTO maintenance_processed_runs (run_id, project_id, processed_at) VALUES (:run, :p, :now)",
                MaintenanceService.p(projectId)
                    .addValue("run", runId.toString())
                    .addValue("now", Timestamp.from(clock.instant()))
            );
            if (claimed == 0) return false;
            Policy policy = maintenance.policyOf(projectId);
            List<Map<String, Object>> tests = jdbc.queryForList(
                "SELECT id, test_key, test_case_id, path, title, project_name, outcome, attempts, CAST(error AS CHAR) error " +
                    "FROM execution_tests WHERE project_id = :p AND run_id = :run AND outcome IN (:counted)",
                MaintenanceService.p(projectId)
                    .addValue("run", runId.toString())
                    .addValue("counted", COUNTED)
            );
            int analysed = 0;
            int newlyFlaky = 0;
            for (Map<String, Object> t : tests) {
                String outcome = t.get("outcome").toString();
                String key = t.get("test_key").toString();
                Map<String, Object> history = history(projectId, key);
                if (
                    fold(projectId, runId, t, outcome, policy, history)
                ) newlyFlaky++;
                if (!ANALYSED.contains(outcome)) continue;
                Map<String, String> error = error((String) t.get("error"));
                int priorPasses =
                    history == null
                        ? priorPasses(projectId, key, runId)
                        : ((Number) history.get("passes")).intValue();
                int priorFlaky =
                    history == null
                        ? 0
                        : ((Number) history.get("flaky_runs")).intValue();
                FailureClassifier.Result result = FailureClassifier.classify(
                    new FailureClassifier.Input(
                        outcome,
                        error.get("message"),
                        error.get("location"),
                        ((Number) t.get("attempts")).intValue(),
                        priorPasses,
                        priorFlaky
                    )
                );
                store(
                    projectId,
                    runId,
                    t,
                    "RULES",
                    result.category(),
                    result.confidence(),
                    result.basis(),
                    result.summary(),
                    result.suggestedAction(),
                    result.evidence(),
                    null
                );
                analysed++;
                if (
                    "LOCATOR".equals(result.category()) &&
                    t.get("test_case_id") != null
                ) {
                    locatorFailures.add(
                        UUID.fromString(t.get("test_case_id").toString())
                    );
                    locatorTests.add(UUID.fromString(t.get("id").toString()));
                }
            }
            if (analysed > 0 || newlyFlaky > 0) events.append(
                EventDraft.of(
                    "maintenance.run_analysed",
                    projectId,
                    EventStage.EXECUTION,
                    newlyFlaky > 0 ? EventSeverity.WARN : EventSeverity.INFO,
                    analysed +
                        " failure(s) classified (inferences until reviewed)" +
                        (newlyFlaky > 0
                            ? "; " + newlyFlaky + " test(s) now flaky"
                            : "")
                ).withRun(runId)
            );
            return true;
        });
        for (int i = 0; i < locatorFailures.size(); i++) {
            try {
                maintenance.proposeFromFailure(
                    projectId,
                    locatorFailures.get(i),
                    locatorTests.get(i)
                );
            } catch (RuntimeException e) {
                log.warn(
                    "Locator repair proposal for case {} failed: {}",
                    locatorFailures.get(i),
                    e.getMessage()
                );
            }
        }
        return Boolean.TRUE.equals(done);
    }

    /** Updates a test's history; returns true when it just became FLAKY. */
    private boolean fold(
        UUID projectId,
        UUID runId,
        Map<String, Object> t,
        String outcome,
        Policy policy,
        Map<String, Object> history
    ) {
        if (history == null && "PASSED".equals(outcome)) return false; // only tests that ever misbehaved are tracked
        List<String> recent =
            history == null
                ? new ArrayList<>()
                : new ArrayList<>(list((String) history.get("recent")));
        recent.add(outcome);
        while (recent.size() > policy.flakyWindow()) recent.remove(0);
        long flakyInWindow = recent.stream().filter("FLAKY"::equals).count();
        String state =
            history == null ? "STABLE" : history.get("state").toString();
        String next = state;
        if (Set.of("STABLE", "SUSPECTED", "RESTORED").contains(state)) {
            if (flakyInWindow >= policy.flakyThreshold()) next = "FLAKY";
            else if ("FLAKY".equals(outcome)) next = "SUSPECTED";
        }
        int passes =
            history == null
                ? 0
                : ((Number) history.get("consecutive_passes")).intValue();
        passes = "PASSED".equals(outcome) ? passes + 1 : 0;
        Instant now = clock.instant();
        jdbc.update(
            "INSERT INTO flaky_tests (project_id, test_key, test_case_id, path, title, project_name, state, runs_observed, flaky_runs, " +
                "failed_runs, consecutive_passes, recent, last_flaky_at, last_run_id, updated_at) VALUES (:p, :key, :case, :path, :title, " +
                ":project, :state, 1, :flaky, :failed, :passes, CAST(:recent AS JSON), :flakyAt, :run, :now) ON DUPLICATE KEY UPDATE " +
                "test_case_id = COALESCE(VALUES(test_case_id), test_case_id), state = VALUES(state), runs_observed = runs_observed + 1, " +
                "flaky_runs = flaky_runs + VALUES(flaky_runs), failed_runs = failed_runs + VALUES(failed_runs), " +
                "consecutive_passes = VALUES(consecutive_passes), recent = VALUES(recent), " +
                "last_flaky_at = COALESCE(VALUES(last_flaky_at), last_flaky_at), last_run_id = VALUES(last_run_id), " +
                "updated_at = VALUES(updated_at), version = version + 1",
            MaintenanceService.p(projectId)
                .addValue("key", t.get("test_key"))
                .addValue("case", t.get("test_case_id"))
                .addValue("path", t.get("path"))
                .addValue(
                    "title",
                    MaintenanceService.clip(
                        String.valueOf(t.get("title")),
                        1000
                    )
                )
                .addValue("project", t.get("project_name"))
                .addValue("state", next)
                .addValue("flaky", "FLAKY".equals(outcome) ? 1 : 0)
                .addValue(
                    "failed",
                    Set.of("FAILED", "TIMED_OUT").contains(outcome) ? 1 : 0
                )
                .addValue("passes", passes)
                .addValue("recent", write(recent))
                .addValue(
                    "flakyAt",
                    "FLAKY".equals(outcome) ? Timestamp.from(now) : null
                )
                .addValue("run", runId.toString())
                .addValue("now", Timestamp.from(now))
        );
        return "FLAKY".equals(next) && !"FLAKY".equals(state);
    }

    private Map<String, Object> history(UUID projectId, String key) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT state, CAST(recent AS CHAR) recent, consecutive_passes, flaky_runs, (runs_observed - flaky_runs - failed_runs) passes " +
                "FROM flaky_tests WHERE project_id = :p AND test_key = :key FOR UPDATE",
            MaintenanceService.p(projectId).addValue("key", key)
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    private int priorPasses(UUID projectId, String key, UUID runId) {
        Long n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM execution_tests WHERE project_id = :p AND test_key = :key AND run_id <> :run AND outcome = 'PASSED'",
            MaintenanceService.p(projectId)
                .addValue("key", key)
                .addValue("run", runId.toString()),
            Long.class
        );
        return n == null ? 0 : n.intValue();
    }

    private void store(
        UUID projectId,
        UUID runId,
        Map<String, Object> t,
        String source,
        String category,
        String confidence,
        String basis,
        String summary,
        String action,
        List<Map<String, String>> evidence,
        UUID aiJob
    ) {
        jdbc.update(
            "INSERT INTO failure_analyses (id, project_id, run_id, execution_test_id, test_case_id, test_key, source, category, confidence, " +
                "basis, summary, suggested_action, evidence, ai_job_id, created_at) VALUES (:id, :p, :run, :test, :case, :key, :source, :cat, " +
                ":conf, :basis, :summary, :action, CAST(:evidence AS JSON), :job, :now) ON DUPLICATE KEY UPDATE category = VALUES(category), " +
                "confidence = VALUES(confidence), basis = VALUES(basis), summary = VALUES(summary), suggested_action = VALUES(suggested_action), " +
                "evidence = VALUES(evidence), ai_job_id = VALUES(ai_job_id), review = 'UNREVIEWED', reviewed_by = NULL, reviewed_at = NULL",
            MaintenanceService.p(projectId)
                .addValue("id", Ids.newId().toString())
                .addValue("run", runId.toString())
                .addValue("test", t.get("id").toString())
                .addValue("case", t.get("test_case_id"))
                .addValue("key", t.get("test_key"))
                .addValue("source", source)
                .addValue("cat", category)
                .addValue("conf", confidence)
                .addValue("basis", basis)
                .addValue("summary", MaintenanceService.clip(summary, 1000))
                .addValue("action", MaintenanceService.clip(action, 1000))
                .addValue("evidence", write(evidence))
                .addValue("job", aiJob == null ? null : aiJob.toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
    }

    // --- AI analysis ------------------------------------------------------------------------------------------

    /** Sends a run's failures to the failure-analysis agent (provider approval and budgets apply as for any AI job). */
    @Transactional
    public AiRequest requestAi(UUID projectId, UUID runId) {
        QaiPrincipal user = access.require(projectId, Permission.EXECUTION_RUN);
        if (runId == null) throw new QaiException(ErrorCode.VALIDATION_FAILED, "runId is required");
        executionStore.load(projectId, runId);
        List<Map<String, Object>> tests = jdbc.queryForList(
            "SELECT t.id, t.title, t.outcome, t.attempts, t.project_name, CAST(t.error AS CHAR) error, a.category FROM execution_tests t " +
                "LEFT JOIN failure_analyses a ON a.project_id = t.project_id AND a.execution_test_id = t.id AND a.source = 'RULES' " +
                "WHERE t.project_id = :p AND t.run_id = :run AND t.outcome IN (:analysed) ORDER BY t.title LIMIT 50",
            MaintenanceService.p(projectId)
                .addValue("run", runId.toString())
                .addValue("analysed", ANALYSED)
        );
        if (tests.isEmpty()) throw new QaiException(
            ErrorCode.CONFLICT,
            "The run has no failed or flaky tests to analyse"
        );
        List<Map<String, Object>> failures = new ArrayList<>();
        Map<String, String> refs = new LinkedHashMap<>();
        int i = 1;
        for (Map<String, Object> t : tests) {
            String ref = "F" + i++;
            refs.put(ref, t.get("id").toString());
            Map<String, String> error = error((String) t.get("error"));
            Map<String, Object> f = new LinkedHashMap<>();
            f.put("reference", ref);
            f.put(
                "title",
                MaintenanceService.clip(String.valueOf(t.get("title")), 300)
            );
            f.put("outcome", t.get("outcome"));
            f.put("attempts", t.get("attempts"));
            f.put("browser", t.get("project_name"));
            f.put(
                "error",
                MaintenanceService.clip(error.getOrDefault("message", ""), 1500)
            );
            if (t.get("category") != null) f.put(
                "ruleCategory",
                t.get("category")
            );
            failures.add(f);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("agents", List.of("failure-analysis"));
        payload.put(
            "prompt",
            "Classify the cause of each failed test from its sanitized error. Use 'unknown' when the evidence does not support a cause; " +
                "never present a guess as certain."
        );
        payload.put("inputs", Map.of("failures", failures));
        payload.put("maxRunMinutes", 10);
        UUID jobId = jobs
            .submit(
                new SubmitJobRequest(
                    projectId,
                    "ai.orchestrate",
                    "ai",
                    payload,
                    null,
                    1,
                    null
                ),
                null,
                Actor.user(user.userId())
            )
            .job()
            .id();
        UUID id = Ids.newId();
        Instant now = clock.instant();
        jdbc.update(
            "INSERT INTO failure_analysis_requests (id, project_id, run_id, job_id, state, references_map, requested_by, created_at) VALUES " +
                "(:id, :p, :run, :job, 'QUEUED', CAST(:refs AS JSON), :by, :now)",
            MaintenanceService.p(projectId)
                .addValue("id", id.toString())
                .addValue("run", runId.toString())
                .addValue("job", jobId.toString())
                .addValue("refs", write(refs))
                .addValue("by", user.userId().toString())
                .addValue("now", Timestamp.from(now))
        );
        audit.record(
            Actor.user(user.userId()),
            "maintenance.ai_analysis_request",
            "execution_run",
            runId.toString(),
            projectId,
            AuditService.Outcome.SUCCESS,
            Map.of("failures", failures.size(), "jobId", jobId.toString())
        );
        return new AiRequest(id, runId, jobId, "QUEUED", null, now);
    }

    /** Collects finished AI analyses (scheduled). */
    public int followAi() {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT r.id, r.project_id, r.run_id, r.job_id, CAST(r.references_map AS CHAR) refs, j.state FROM failure_analysis_requests r " +
                "JOIN jobs j ON j.id = r.job_id WHERE r.state = 'QUEUED' AND j.state IN ('SUCCEEDED', 'PARTIALLY_SUCCEEDED', 'FAILED', 'CANCELLED') LIMIT 20",
            new MapSqlParameterSource()
        );
        int n = 0;
        for (Map<String, Object> r : rows) {
            UUID projectId = UUID.fromString(r.get("project_id").toString());
            UUID requestId = UUID.fromString(r.get("id").toString());
            UUID runId = UUID.fromString(r.get("run_id").toString());
            UUID jobId = UUID.fromString(r.get("job_id").toString());
            Map<String, String> refs = map((String) r.get("refs"));
            List<String> outputs = jdbc.queryForList(
                "SELECT CAST(output AS CHAR) FROM agent_tasks WHERE project_id = :p AND job_id = :job AND agent_type = 'failure-analysis' " +
                    "AND state = 'SUCCEEDED' AND output IS NOT NULL",
                MaintenanceService.p(projectId).addValue(
                    "job",
                    jobId.toString()
                ),
                String.class
            );
            int stored = 0;
            for (String output : outputs)
                stored += storeAi(projectId, runId, jobId, refs, output);
            String error =
                stored > 0
                    ? null
                    : "The failure-analysis agent produced no analysis (job " +
                      r.get("state").toString().toLowerCase(Locale.ROOT) +
                      ")";
            jdbc.update(
                "UPDATE failure_analysis_requests SET state = :state, error = :error, finished_at = :now WHERE id = :id",
                new MapSqlParameterSource()
                    .addValue("id", requestId.toString())
                    .addValue("state", stored > 0 ? "COMPLETED" : "FAILED")
                    .addValue("error", error)
                    .addValue("now", Timestamp.from(clock.instant()))
            );
            n++;
        }
        return n;
    }

    @SuppressWarnings("unchecked")
    private int storeAi(
        UUID projectId,
        UUID runId,
        UUID jobId,
        Map<String, String> refs,
        String output
    ) {
        Map<String, Object> out = readMap(output);
        Object analyses = out.get("analyses");
        if (!(analyses instanceof List<?> list)) return 0;
        int n = 0;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> raw)) continue;
            Map<String, Object> a = (Map<String, Object>) raw;
            String testId = refs.get(String.valueOf(a.get("reference")));
            if (testId == null) continue;
            List<Map<String, Object>> test = jdbc.queryForList(
                "SELECT id, test_case_id, test_key FROM execution_tests WHERE project_id = :p AND id = :id",
                MaintenanceService.p(projectId).addValue("id", testId)
            );
            if (test.isEmpty()) continue;
            String category = switch (String.valueOf(a.get("category"))) {
                case "product-bug" -> "APPLICATION_DEFECT";
                case "test-bug" -> "AUTOMATION_DEFECT";
                case "environment" -> "ENVIRONMENT";
                case "flaky" -> "FLAKY";
                default -> "UNKNOWN";
            };
            String confidence = String.valueOf(
                a.getOrDefault("confidence", "low")
            ).toUpperCase(Locale.ROOT);
            if (
                !Set.of("HIGH", "MEDIUM", "LOW").contains(confidence)
            ) confidence = "LOW";
            store(
                projectId,
                runId,
                test.get(0),
                "AI",
                category,
                confidence,
                "INFERENCE",
                "AI inference: " +
                    MaintenanceService.clip(
                        String.valueOf(a.getOrDefault("rootCause", "")),
                        900
                    ),
                MaintenanceService.clip(
                    String.valueOf(a.getOrDefault("suggestedFix", "")),
                    1000
                ),
                List.of(
                    Map.of(
                        "kind",
                        "ai",
                        "text",
                        "failure-analysis agent, job " + jobId
                    )
                ),
                jobId
            );
            n++;
        }
        return n;
    }

    // --- reads and decisions ----------------------------------------------------------------------------------

    public List<FlakyTest> flaky(UUID projectId, String state) {
        access.require(projectId, Permission.EXECUTION_READ);
        Policy policy = maintenance.policyOf(projectId);
        return jdbc.query(
            "SELECT * , CAST(recent AS CHAR) recent_json FROM flaky_tests WHERE project_id = :p AND (:state IS NULL OR state = :state) " +
                "AND (:state IS NOT NULL OR state <> 'STABLE') ORDER BY FIELD(state, 'QUARANTINED', 'FLAKY', 'INVESTIGATING', 'SUSPECTED', " +
                "'RESTORED', 'STABLE'), flaky_runs DESC LIMIT 500",
            MaintenanceService.p(projectId).addValue("state", state),
            (rs, n) -> flaky(rs, policy)
        );
    }

    @Transactional
    public FlakyTest decide(UUID projectId, String testKey, Decision d) {
        QaiPrincipal user = access.require(projectId, Permission.EXECUTION_RUN);
        if (d == null || d.state() == null) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "state is required"
        );
        String next = d.state();
        if (
            !Set.of("QUARANTINED", "INVESTIGATING", "RESTORED").contains(next)
        ) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "state: QUARANTINED, INVESTIGATING or RESTORED"
        );
        if (
            "QUARANTINED".equals(next) &&
            (d.reason() == null || d.reason().isBlank())
        ) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "reason is required to quarantine a test"
        );
        Instant now = clock.instant();
        int n = jdbc.update(
            "UPDATE flaky_tests SET state = :state, reason = COALESCE(:reason, reason), notes = COALESCE(:notes, notes), " +
                "quarantined_at = CASE WHEN :state = 'QUARANTINED' THEN :now WHEN :state = 'RESTORED' THEN NULL ELSE quarantined_at END, " +
                "quarantined_by = CASE WHEN :state = 'QUARANTINED' THEN :by WHEN :state = 'RESTORED' THEN NULL ELSE quarantined_by END, " +
                "consecutive_passes = CASE WHEN :state = 'RESTORED' THEN 0 ELSE consecutive_passes END, updated_at = :now, version = version + 1 " +
                "WHERE project_id = :p AND test_key = :key",
            MaintenanceService.p(projectId)
                .addValue("state", next)
                .addValue("reason", MaintenanceService.clip(d.reason(), 500))
                .addValue("notes", MaintenanceService.clip(d.notes(), 2000))
                .addValue("by", user.userId().toString())
                .addValue("key", testKey)
                .addValue("now", Timestamp.from(now))
        );
        if (n == 0) throw QaiException.notFound("Tracked test", testKey);
        audit.record(
            Actor.user(user.userId()),
            "maintenance.flaky_" + next.toLowerCase(Locale.ROOT),
            "flaky_test",
            testKey,
            projectId,
            AuditService.Outcome.SUCCESS,
            d.reason() == null
                ? Map.of()
                : Map.of("reason", MaintenanceService.clip(d.reason(), 200))
        );
        events.append(
            EventDraft.of(
                "maintenance.flaky_" + next.toLowerCase(Locale.ROOT),
                projectId,
                EventStage.EXECUTION,
                "QUARANTINED".equals(next)
                    ? EventSeverity.WARN
                    : EventSeverity.INFO,
                switch (next) {
                    case "QUARANTINED" -> "Test quarantined (it keeps running; its results are reported separately)";
                    case "INVESTIGATING" -> "Test marked for investigation";
                    default -> "Test restored from quarantine";
                }
            ).withMetadata(Map.of("testKey", testKey))
        );
        return flaky(projectId, null)
            .stream()
            .filter(f -> f.testKey().equals(testKey))
            .findFirst()
            .orElseThrow();
    }

    /** Controlled re-run of one tracked test with bounded retries, in the environment and config of its last run. */
    public UUID rerun(UUID projectId, String testKey, int retries) {
        QaiPrincipal user = access.require(projectId, Permission.EXECUTION_RUN);
        if (retries < 0 || retries > 3) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "retries: 0-3"
        );
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT test_case_id, last_run_id FROM flaky_tests WHERE project_id = :p AND test_key = :key",
            MaintenanceService.p(projectId).addValue("key", testKey)
        );
        if (rows.isEmpty()) throw QaiException.notFound(
            "Tracked test",
            testKey
        );
        Object caseId = rows.get(0).get("test_case_id");
        Object lastRun = rows.get(0).get("last_run_id");
        if (caseId == null || lastRun == null) throw new QaiException(
            ErrorCode.CONFLICT,
            "The test is not mapped to a test case"
        );
        ExecutionStore.Run run = executionStore.load(
            projectId,
            UUID.fromString(lastRun.toString())
        );
        Config c = run.config();
        Config bounded = new Config(
            c.browsers(),
            1,
            1,
            retries,
            c.testTimeoutMs(),
            c.runTimeoutMinutes(),
            c.headless(),
            c.screenshots(),
            c.video(),
            "ON",
            c.failureBehavior(),
            c.maxFailures(),
            c.role(),
            c.testDataProfile(),
            c.includeMutations()
        );
        UUID id = executions.start(
            projectId,
            new ExecutionService.Request(
                run.environmentId(),
                new Selection(
                    "CASES",
                    List.of(UUID.fromString(caseId.toString())),
                    null,
                    null,
                    null,
                    null,
                    null
                ),
                bounded,
                null
            ),
            new ExecutionService.Starter(
                "MANUAL",
                Actor.user(user.userId()),
                user.userId().toString(),
                null
            ),
            null
        );
        return id;
    }

    public List<Analysis> analyses(
        UUID projectId,
        UUID runId,
        String category
    ) {
        access.require(projectId, Permission.EXECUTION_READ);
        return jdbc.query(
            "SELECT a.*, CAST(a.evidence AS CHAR) evidence_json, t.title FROM failure_analyses a JOIN execution_tests t ON t.project_id = " +
                "a.project_id AND t.id = a.execution_test_id WHERE a.project_id = :p AND (:run IS NULL OR a.run_id = :run) AND " +
                "(:cat IS NULL OR a.category = :cat) ORDER BY a.created_at DESC, a.source LIMIT 500",
            MaintenanceService.p(projectId)
                .addValue("run", runId == null ? null : runId.toString())
                .addValue("cat", category),
            this::analysis
        );
    }

    @Transactional
    public Analysis review(UUID projectId, UUID analysisId, String review) {
        QaiPrincipal user = access.require(projectId, Permission.EXECUTION_RUN);
        if (
            !Set.of("CONFIRMED", "REJECTED", "UNREVIEWED").contains(review)
        ) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "review: CONFIRMED, REJECTED or UNREVIEWED"
        );
        int n = jdbc.update(
            "UPDATE failure_analyses SET review = :review, reviewed_by = :by, reviewed_at = :now WHERE project_id = :p AND id = :id",
            MaintenanceService.p(projectId)
                .addValue("review", review)
                .addValue(
                    "by",
                    "UNREVIEWED".equals(review)
                        ? null
                        : user.userId().toString()
                )
                .addValue(
                    "now",
                    "UNREVIEWED".equals(review)
                        ? null
                        : Timestamp.from(clock.instant())
                )
                .addValue("id", analysisId.toString())
        );
        if (n == 0) throw QaiException.notFound("Failure analysis", analysisId);
        audit.record(
            Actor.user(user.userId()),
            "maintenance.analysis_review",
            "failure_analysis",
            analysisId.toString(),
            projectId,
            AuditService.Outcome.SUCCESS,
            Map.of("review", review)
        );
        return jdbc
            .query(
                "SELECT a.*, CAST(a.evidence AS CHAR) evidence_json, t.title FROM failure_analyses a JOIN execution_tests t ON " +
                    "t.project_id = a.project_id AND t.id = a.execution_test_id WHERE a.project_id = :p AND a.id = :id",
                MaintenanceService.p(projectId).addValue(
                    "id",
                    analysisId.toString()
                ),
                this::analysis
            )
            .get(0);
    }

    public List<AiRequest> aiRequests(UUID projectId, UUID runId) {
        access.require(projectId, Permission.EXECUTION_READ);
        return jdbc.query(
            "SELECT id, run_id, job_id, state, error, created_at FROM failure_analysis_requests WHERE project_id = :p AND " +
                "(:run IS NULL OR run_id = :run) ORDER BY created_at DESC LIMIT 50",
            MaintenanceService.p(projectId).addValue(
                "run",
                runId == null ? null : runId.toString()
            ),
            (rs, n) ->
                new AiRequest(
                    UUID.fromString(rs.getString(1)),
                    UUID.fromString(rs.getString(2)),
                    UUID.fromString(rs.getString(3)),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getTimestamp(6).toInstant()
                )
        );
    }

    // --- mapping ----------------------------------------------------------------------------------------------

    private FlakyTest flaky(ResultSet rs, Policy policy) throws SQLException {
        String state = rs.getString("state");
        int passes = rs.getInt("consecutive_passes");
        return new FlakyTest(
            rs.getString("test_key"),
            rs.getString("test_case_id") == null
                ? null
                : UUID.fromString(rs.getString("test_case_id")),
            rs.getString("path"),
            rs.getString("title"),
            rs.getString("project_name"),
            state,
            rs.getInt("runs_observed"),
            rs.getInt("flaky_runs"),
            rs.getInt("failed_runs"),
            passes,
            list(rs.getString("recent_json")),
            Set.of("QUARANTINED", "INVESTIGATING", "FLAKY").contains(state) &&
                passes >= policy.restoreAfterPasses(),
            instant(rs.getTimestamp("last_flaky_at")),
            instant(rs.getTimestamp("quarantined_at")),
            rs.getString("quarantined_by"),
            rs.getString("reason"),
            rs.getString("notes"),
            rs.getTimestamp("updated_at").toInstant()
        );
    }

    private Analysis analysis(ResultSet rs, int n) throws SQLException {
        return new Analysis(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("run_id")),
            UUID.fromString(rs.getString("execution_test_id")),
            rs.getString("test_case_id") == null
                ? null
                : UUID.fromString(rs.getString("test_case_id")),
            rs.getString("test_key"),
            rs.getString("title"),
            rs.getString("source"),
            rs.getString("category"),
            rs.getString("confidence"),
            rs.getString("basis"),
            rs.getString("summary"),
            rs.getString("suggested_action"),
            readEvidence(rs.getString("evidence_json")),
            rs.getString("review"),
            rs.getString("reviewed_by"),
            rs.getTimestamp("created_at").toInstant()
        );
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    private Map<String, String> error(String value) {
        Map<String, String> out = new LinkedHashMap<>();
        if (value == null || value.isBlank()) return out;
        Map<String, Object> m = readMap(value);
        if (m.get("message") != null) out.put(
            "message",
            m.get("message").toString()
        );
        if (m.get("location") != null) out.put(
            "location",
            m.get("location").toString()
        );
        return out;
    }

    private List<String> list(String value) {
        if (value == null) return new ArrayList<>();
        try {
            return json.readValue(value, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored test history is unreadable",
                e
            );
        }
    }

    private List<Map<String, String>> readEvidence(String value) {
        try {
            return json.readValue(
                value,
                new TypeReference<List<Map<String, String>>>() {}
            );
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored analysis evidence is unreadable",
                e
            );
        }
    }

    private Map<String, String> map(String value) {
        try {
            return json.readValue(
                value,
                new TypeReference<Map<String, String>>() {}
            );
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored references are unreadable",
                e
            );
        }
    }

    private Map<String, Object> readMap(String value) {
        try {
            Map<String, Object> m = json.readValue(
                value,
                new TypeReference<Map<String, Object>>() {}
            );
            return m == null ? Map.of() : m;
        } catch (JsonProcessingException e) {
            return Map.of("message", MaintenanceService.clip(value, 2000));
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Test health data is not serialisable",
                e
            );
        }
    }
}
