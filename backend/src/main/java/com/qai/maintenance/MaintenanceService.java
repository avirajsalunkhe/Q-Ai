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
import com.qai.discovery.ChangeDetectionService;
import com.qai.discovery.ChangeDetectionService.ChangeItem;
import com.qai.discovery.ChangeDetectionService.Replacement;
import com.qai.discovery.ChangeDetectionService.ReportDetail;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.generation.ScriptRunService;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseService;
import com.qai.testcases.TestCaseService.Repointed;
import com.qai.testcases.TestCaseStore;
import com.qai.testcases.TestCaseStore.Existing;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 * Maintenance decisions for change reports and locator repairs.
 *
 * <ul>
 *   <li>Nothing affecting scripts changed (or no test case is affected): no regeneration at all, so an unchanged
 *       re-exploration never produces new files.</li>
 *   <li>Locator changes become repair proposals: the case's evidence moves to the equivalent element (nothing else in
 *       the case changes); HIGH-confidence repairs are applied automatically only when the project policy allows it.
 *       An applied repair is validated by a deterministic regeneration of its module; if that run is rejected the
 *       repair is reverted and the repository keeps its last validated version.</li>
 *   <li>Other changes regenerate only the affected modules (unchanged files keep their version, so API specs stay
 *       untouched when only the UI changed); removals, permission and rule changes are proposed for review, never
 *       applied: missing evidence deletes nothing.</li>
 * </ul>
 */
@Service
public class MaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(
        MaintenanceService.class
    );
    static final String ACTOR = "maintenance";
    private static final Set<String> REVIEW = Set.of(
        "REMOVED",
        "PERMISSION",
        "BUSINESS_RULE"
    );
    private static final Set<String> DONE = Set.of("PUBLISHED", "NO_CHANGES");
    private static final Set<String> FAILED_RUN = Set.of(
        "REJECTED",
        "FAILED",
        "CANCELLED"
    );

    public record Policy(
        boolean autoRegenerate,
        boolean autoPublishRepairs,
        int flakyWindow,
        int flakyThreshold,
        int restoreAfterPasses
    ) {
        static final Policy DEFAULT = new Policy(true, false, 10, 2, 5);
    }

    public record Repair(
        UUID id,
        UUID testCaseId,
        String testCaseKey,
        String source,
        UUID reportId,
        UUID executionTestId,
        UUID pageId,
        UUID originalElementId,
        String originalLocator,
        UUID candidateElementId,
        String candidateLocator,
        String confidence,
        String rationale,
        List<String> checks,
        String state,
        int caseVersionBefore,
        Integer caseVersionAfter,
        UUID scriptRunId,
        String error,
        String decidedBy,
        Instant createdAt,
        Instant updatedAt
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ChangeDetectionService changes;
    private final TestCaseService testCases;
    private final TestCaseStore caseStore;
    private final ScriptRunService scriptRuns;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    public MaintenanceService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        ChangeDetectionService changes,
        TestCaseService testCases,
        TestCaseStore caseStore,
        ScriptRunService scriptRuns,
        ProjectEventLog events,
        AuditService audit,
        ObjectMapper json,
        Clock clock,
        PlatformTransactionManager transactions
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.changes = changes;
        this.testCases = testCases;
        this.caseStore = caseStore;
        this.scriptRuns = scriptRuns;
        this.events = events;
        this.audit = audit;
        this.tx = new TransactionTemplate(transactions);
        this.json = json;
        this.clock = clock;
    }

    // --- policy -----------------------------------------------------------------------------------------------

    public Policy policy(UUID projectId) {
        access.require(projectId, Permission.SCRIPT_READ);
        return policyOf(projectId);
    }

    @Transactional
    public Policy updatePolicy(UUID projectId, Policy in) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.PROJECT_UPDATE
        );
        if (in == null) throw invalid("policy is required");
        if (in.flakyWindow() < 3 || in.flakyWindow() > 50) throw invalid(
            "flakyWindow: 3-50"
        );
        if (
            in.flakyThreshold() < 1 || in.flakyThreshold() > in.flakyWindow()
        ) throw invalid("flakyThreshold: 1-flakyWindow");
        if (
            in.restoreAfterPasses() < 1 || in.restoreAfterPasses() > 100
        ) throw invalid("restoreAfterPasses: 1-100");
        jdbc.update(
            "INSERT INTO maintenance_policies (project_id, auto_regenerate, auto_publish_repairs, flaky_window, flaky_threshold, " +
                "restore_after_passes, updated_by, updated_at) VALUES (:p, :regen, :auto, :window, :threshold, :restore, :by, :now) " +
                "ON DUPLICATE KEY UPDATE auto_regenerate = VALUES(auto_regenerate), auto_publish_repairs = VALUES(auto_publish_repairs), " +
                "flaky_window = VALUES(flaky_window), flaky_threshold = VALUES(flaky_threshold), " +
                "restore_after_passes = VALUES(restore_after_passes), updated_by = VALUES(updated_by), updated_at = VALUES(updated_at), " +
                "version = version + 1",
            p(projectId)
                .addValue("regen", in.autoRegenerate())
                .addValue("auto", in.autoPublishRepairs())
                .addValue("window", in.flakyWindow())
                .addValue("threshold", in.flakyThreshold())
                .addValue("restore", in.restoreAfterPasses())
                .addValue("by", user.userId().toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
        audit.record(
            Actor.user(user.userId()),
            "maintenance.policy_update",
            "maintenance_policy",
            projectId.toString(),
            projectId,
            AuditService.Outcome.SUCCESS,
            Map.of(
                "autoRegenerate",
                in.autoRegenerate(),
                "autoPublishRepairs",
                in.autoPublishRepairs()
            )
        );
        return policyOf(projectId);
    }

    Policy policyOf(UUID projectId) {
        List<Policy> rows = jdbc.query(
            "SELECT auto_regenerate, auto_publish_repairs, flaky_window, flaky_threshold, restore_after_passes FROM maintenance_policies " +
                "WHERE project_id = :p",
            p(projectId),
            (rs, n) ->
                new Policy(
                    rs.getBoolean(1),
                    rs.getBoolean(2),
                    rs.getInt(3),
                    rs.getInt(4),
                    rs.getInt(5)
                )
        );
        return rows.isEmpty() ? Policy.DEFAULT : rows.get(0);
    }

    // --- change reports ---------------------------------------------------------------------------------------

    /** Compares finished explorations and acts on unprocessed reports (scheduled). Returns the reports handled. */
    public int processChanges() {
        int handled = 0;
        for (ChangeDetectionService.Pending pending : changes.pending(20)) {
            try {
                changes.detect(
                    pending.projectId(),
                    pending.snapshotId(),
                    pending.jobState()
                );
            } catch (RuntimeException e) {
                log.warn(
                    "Change detection for exploration {} failed: {}",
                    pending.snapshotId(),
                    e.getMessage()
                );
            }
        }
        for (ReportDetail report : changes.unprocessed(20)) {
            try {
                if (process(report)) handled++;
            } catch (RuntimeException e) {
                log.warn(
                    "Maintenance of change report {} failed: {}",
                    report.report().id(),
                    e.getMessage()
                );
            }
        }
        return handled;
    }

    /** Returns false when the report must be retried later (a generation run is busy). */
    boolean process(ReportDetail detail) {
        var report = detail.report();
        UUID projectId = projectOf(report.id());
        if ("BASELINE".equals(report.state())) {
            changes.markProcessed(
                projectId,
                report.id(),
                "NONE",
                "First exploration: stored as the baseline",
                null,
                List.of()
            );
            return true;
        }
        Policy policy = policyOf(projectId);
        Set<UUID> regenerateCases = new LinkedHashSet<>();
        Set<UUID> regenerateModules = new LinkedHashSet<>();
        Map<UUID, List<String>> review = new LinkedHashMap<>();
        int repairs = 0;
        for (ChangeItem item : detail.items()) {
            if (!item.affectsScripts()) continue;
            if ("LOCATOR".equals(item.classification())) {
                for (UUID caseId : item.impactedCases()) {
                    if (
                        item.previousRefId() != null &&
                        item.refId() != null &&
                        propose(
                            projectId,
                            caseId,
                            item.previousRefId(),
                            item.refId(),
                            "CHANGE_DETECTION",
                            report.id(),
                            null,
                            item.confidence(),
                            List.of(
                                "change detection: same page, element kind, role and normalized accessible name"
                            ),
                            item.summary()
                        ).isPresent()
                    ) repairs++;
                }
            } else if (REVIEW.contains(item.classification())) {
                for (UUID caseId : item.impactedCases())
                    review
                        .computeIfAbsent(caseId, k -> new ArrayList<>())
                        .add(item.classification() + ": " + item.summary());
            } else {
                regenerateCases.addAll(item.impactedCases());
                if (
                    "MODULE".equals(item.targetKind()) &&
                    item.moduleId() != null
                ) {
                    regenerateModules.add(item.moduleId());
                    Object merged =
                        item.after() == null
                            ? null
                            : item.after().get("mergedInto");
                    if (merged != null) regenerateModules.add(
                        UUID.fromString(merged.toString())
                    );
                }
            }
        }
        if (!review.isEmpty()) proposeReview(projectId, report.id(), review);
        Set<UUID> modules = new LinkedHashSet<>(regenerateModules);
        modules.addAll(modulesOf(projectId, regenerateCases));
        List<UUID> affected = List.copyOf(modules);
        String note;
        if (modules.isEmpty()) {
            note =
                repairs + review.size() == 0
                    ? "No test case or script is affected by the detected changes"
                    : repairs +
                      " locator repair(s) and " +
                      review.size() +
                      " case review(s) proposed";
            changes.markProcessed(
                projectId,
                report.id(),
                repairs + review.size() == 0 ? "SKIPPED" : "PENDING_REVIEW",
                note,
                null,
                affected
            );
            return true;
        }
        if (!policy.autoRegenerate()) {
            changes.markProcessed(
                projectId,
                report.id(),
                "PENDING_REVIEW",
                "Automatic regeneration is off; " +
                    modules.size() +
                    " module(s) affected",
                null,
                affected
            );
            return true;
        }
        Optional<UUID> run = regenerate(
            projectId,
            affected,
            "maintenance:report:" + report.id()
        );
        if (run.isEmpty()) return false;
        changes.markProcessed(
            projectId,
            report.id(),
            "QUEUED",
            "Regenerating " +
                modules.size() +
                " affected module(s); unchanged files keep their version",
            run.get(),
            affected
        );
        return true;
    }

    private void proposeReview(
        UUID projectId,
        UUID reportId,
        Map<UUID, List<String>> review
    ) {
        List<Map<String, Object>> items = new ArrayList<>();
        review.forEach((caseId, reasons) ->
            items.add(
                Map.of(
                    "testCaseId",
                    caseId.toString(),
                    "action",
                    "REVIEW",
                    "reasons",
                    reasons
                )
            )
        );
        jdbc.update(
            "INSERT INTO change_sets (id, project_id, source_job_id, kind, status, title, items, created_at, updated_at) VALUES " +
                "(:id, :p, NULL, 'TEST_CASES', 'PROPOSED', :title, CAST(:items AS JSON), :now, :now)",
            p(projectId)
                .addValue("id", Ids.newId().toString())
                .addValue(
                    "title",
                    "Review " +
                        review.size() +
                        " test case(s) affected by change report " +
                        reportId
                )
                .addValue("items", write(items))
                .addValue("now", Timestamp.from(clock.instant()))
        );
        events.append(
            EventDraft.of(
                "maintenance.review_proposed",
                projectId,
                EventStage.TEST_DESIGN,
                EventSeverity.WARN,
                review.size() +
                    " test case(s) need review after removals, permission or rule changes (nothing was deleted)"
            ).withMetadata(
                Map.of("reportId", reportId.toString(), "cases", review.size())
            )
        );
    }

    // --- locator repairs --------------------------------------------------------------------------------------

    /** Proposes moving a case's evidence from a stale element to an equivalent one (idempotent per pair). */
    Optional<UUID> propose(
        UUID projectId,
        UUID caseId,
        UUID original,
        UUID candidate,
        String source,
        UUID reportId,
        UUID executionTestId,
        String confidence,
        List<String> checks,
        String rationale
    ) {
        Existing c = caseStore.find(projectId, caseId).orElse(null);
        if (c == null || "ARCHIVED".equals(c.status())) return Optional.empty();
        Content content = caseStore
            .content(projectId, caseId, null)
            .orElse(null);
        if (
            content == null || content.evidenceRefs() == null
        ) return Optional.empty();
        boolean cites = false;
        for (Ref r : content.evidenceRefs())
            if (
                "UI_ELEMENT".equals(r.kind()) && original.equals(r.id())
            ) cites = true;
        if (!cites) return Optional.empty();
        String originalLocator = changes.locator(projectId, original);
        String candidateLocator = changes.locator(projectId, candidate);
        if (
            originalLocator == null || candidateLocator == null
        ) return Optional.empty();
        List<String> allChecks = new ArrayList<>(checks);
        allChecks.add(
            "only the evidence reference changes; steps and expected results are untouched"
        );
        UUID id = Ids.newId();
        Instant now = clock.instant();
        int inserted = jdbc.update(
            "INSERT IGNORE INTO locator_repairs (id, project_id, test_case_id, source, report_id, execution_test_id, page_id, " +
                "original_element_id, original_locator, candidate_element_id, candidate_locator, confidence, rationale, checks, state, " +
                "case_version_before, created_at, updated_at) SELECT :id, :p, :case, :source, :report, :test, e.page_id, :orig, :ol, " +
                ":cand, :cl, :conf, :why, CAST(:checks AS JSON), 'PROPOSED', :v, :now, :now FROM ui_elements e " +
                "WHERE e.project_id = :p AND e.id = :cand",
            p(projectId)
                .addValue("id", id.toString())
                .addValue("case", caseId.toString())
                .addValue("source", source)
                .addValue(
                    "report",
                    reportId == null ? null : reportId.toString()
                )
                .addValue(
                    "test",
                    executionTestId == null ? null : executionTestId.toString()
                )
                .addValue("orig", original.toString())
                .addValue("ol", clip(originalLocator, 1000))
                .addValue("cand", candidate.toString())
                .addValue("cl", clip(candidateLocator, 1000))
                .addValue("conf", confidence)
                .addValue("why", clip(rationale, 1000))
                .addValue("checks", write(allChecks))
                .addValue("v", c.currentVersion())
                .addValue("now", Timestamp.from(now))
        );
        if (inserted == 0) return Optional.empty();
        events.append(
            EventDraft.of(
                "maintenance.repair_proposed",
                projectId,
                EventStage.VALIDATION,
                EventSeverity.INFO,
                "Locator repair proposed for " +
                    c.key() +
                    " (" +
                    confidence +
                    " confidence): " +
                    clip(originalLocator, 120) +
                    " → " +
                    clip(candidateLocator, 120)
            ).withMetadata(
                Map.of(
                    "repairId",
                    id.toString(),
                    "testCaseId",
                    caseId.toString()
                )
            )
        );
        if (
            policyOf(projectId).autoPublishRepairs() &&
            "HIGH".equals(confidence)
        ) {
            apply(projectId, id, Actor.system(ACTOR), ACTOR + ":auto");
        }
        return Optional.of(id);
    }

    /** Proposes a repair for a test whose failure points at a stale locator (from failure analysis). */
    int proposeFromFailure(UUID projectId, UUID caseId, UUID executionTestId) {
        Content content = caseStore
            .content(projectId, caseId, null)
            .orElse(null);
        if (content == null || content.evidenceRefs() == null) return 0;
        int n = 0;
        for (Ref r : content.evidenceRefs()) {
            if (!"UI_ELEMENT".equals(r.kind()) || r.id() == null) continue;
            Optional<Replacement> found = changes.replacement(
                projectId,
                r.id()
            );
            if (found.isEmpty()) continue;
            Replacement rep = found.get();
            if (
                propose(
                    projectId,
                    caseId,
                    r.id(),
                    rep.elementId(),
                    "FAILURE",
                    null,
                    executionTestId,
                    rep.confidence(),
                    rep.checks(),
                    "The test failed on a locator and a newer equivalent element was observed on the same page"
                ).isPresent()
            ) n++;
        }
        return n;
    }

    public List<Repair> repairs(UUID projectId, String state) {
        access.require(projectId, Permission.SCRIPT_READ);
        return jdbc.query(
            REPAIR +
                "WHERE r.project_id = :p AND (:state IS NULL OR r.state = :state) ORDER BY r.created_at DESC LIMIT 200",
            p(projectId).addValue("state", state),
            this::repair
        );
    }

    public Repair approve(UUID projectId, UUID repairId) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        apply(
            projectId,
            repairId,
            Actor.user(user.userId()),
            user.userId().toString()
        );
        return repair(projectId, repairId);
    }

    @Transactional
    public Repair reject(UUID projectId, UUID repairId) {
        QaiPrincipal user = access.require(projectId, Permission.SCRIPT_EDIT);
        int n = jdbc.update(
            "UPDATE locator_repairs SET state = 'REJECTED', decided_by = :by, decided_at = :now, updated_at = :now WHERE project_id = :p " +
                "AND id = :id AND state = 'PROPOSED'",
            p(projectId)
                .addValue("id", repairId.toString())
                .addValue("by", user.userId().toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
        if (n == 0) throw new QaiException(
            ErrorCode.CONFLICT,
            "Only a proposed repair can be rejected"
        );
        audit.record(
            Actor.user(user.userId()),
            "maintenance.repair_reject",
            "locator_repair",
            repairId.toString(),
            projectId,
            AuditService.Outcome.SUCCESS,
            Map.of()
        );
        return repair(projectId, repairId);
    }

    /** Applies a proposed repair: the case's evidence is re-pointed, then its module is regenerated and validated. */
    private void apply(
        UUID projectId,
        UUID repairId,
        Actor actor,
        String decidedBy
    ) {
        Repair r = repair(projectId, repairId);
        if (!"PROPOSED".equals(r.state())) throw new QaiException(
            ErrorCode.CONFLICT,
            "Only a proposed repair can be applied"
        );
        // Re-pointing the case, the repair's state, the audit entry and the event commit together.
        try {
            tx.executeWithoutResult(status -> {
                Repointed done = testCases.repointEvidence(
                            projectId,
                            r.testCaseId(),
                            r.originalElementId(),
                            r.candidateElementId(),
                            r.caseVersionBefore(),
                            ACTOR,
                            "Locator repair " +
                                repairId +
                                ": " +
                                clip(r.originalLocator(), 100) +
                                " → " +
                                clip(r.candidateLocator(), 100)
                        );
                jdbc.update(
                    "UPDATE locator_repairs SET state = 'APPLIED', case_version_after = :v, decided_by = :by, decided_at = :now, updated_at = :now " +
                        "WHERE project_id = :p AND id = :id",
                    p(projectId)
                        .addValue("id", repairId.toString())
                        .addValue("v", done.versionAfter())
                        .addValue("by", decidedBy)
                        .addValue("now", Timestamp.from(clock.instant()))
                );
                // Other proposals for the same stale element of this case are now moot.
                jdbc.update(
                    "UPDATE locator_repairs SET state = 'SUPERSEDED', updated_at = :now WHERE project_id = :p AND test_case_id = :case AND " +
                        "original_element_id = :orig AND state = 'PROPOSED' AND id <> :id",
                    p(projectId)
                        .addValue("case", r.testCaseId().toString())
                        .addValue("orig", r.originalElementId().toString())
                        .addValue("id", repairId.toString())
                        .addValue("now", Timestamp.from(clock.instant()))
                );
                audit.record(
                    actor,
                    "maintenance.repair_apply",
                    "locator_repair",
                    repairId.toString(),
                    projectId,
                    AuditService.Outcome.SUCCESS,
                    Map.of(
                        "testCaseId",
                        r.testCaseId().toString(),
                        "caseVersion",
                        done.versionAfter()
                    )
                );
                events.append(
                    EventDraft.of(
                        "maintenance.repair_applied",
                        projectId,
                        EventStage.VALIDATION,
                        EventSeverity.INFO,
                        "Locator repair applied to " +
                            done.key() +
                            "; its scripts are regenerated and validated before publication"
                    ).withMetadata(
                        Map.of(
                            "repairId",
                            repairId.toString(),
                            "testCaseId",
                            r.testCaseId().toString()
                        )
                    )
                );
            });
        } catch (QaiException e) {
            jdbc.update(
                "UPDATE locator_repairs SET state = 'SUPERSEDED', error = :error, updated_at = :now WHERE project_id = :p AND id = :id",
                p(projectId)
                    .addValue("id", repairId.toString())
                    .addValue("error", clip(e.getMessage(), 1000))
                    .addValue("now", Timestamp.from(clock.instant()))
            );
            throw e;
        }
        followRepairs(projectId);
    }

    /**
     * Queues one regeneration for applied repairs without a run, and settles repairs whose run ended: published
     * (or nothing to change) → PUBLISHED; rejected or failed → FAILED, and the case's evidence is restored.
     */
    public int followRepairs(UUID projectId) {
        int changed = 0;
        List<Repair> waiting = jdbc.query(
            REPAIR +
                "WHERE r.project_id = :p AND r.state = 'APPLIED' ORDER BY r.created_at",
            p(projectId),
            this::repair
        );
        List<Repair> unscheduled = waiting
            .stream()
            .filter(r -> r.scriptRunId() == null)
            .toList();
        if (!unscheduled.isEmpty()) {
            List<UUID> modules = List.copyOf(
                modulesOf(
                    projectId,
                    unscheduled.stream().map(Repair::testCaseId).toList()
                )
            );
            Optional<UUID> run = regenerate(
                projectId,
                modules,
                "maintenance:repairs:" + unscheduled.get(0).id()
            );
            if (run.isPresent()) for (Repair r : unscheduled)
                jdbc.update(
                    "UPDATE locator_repairs SET script_run_id = :run, updated_at = :now WHERE project_id = :p AND id = :id",
                    p(projectId)
                        .addValue("run", run.get().toString())
                        .addValue("id", r.id().toString())
                        .addValue("now", Timestamp.from(clock.instant()))
                );
        }
        for (Repair r : waiting) {
            if (r.scriptRunId() == null) continue;
            String state = scriptRuns
                .runState(projectId, r.scriptRunId())
                .orElse("FAILED");
            if (DONE.contains(state)) {
                jdbc.update(
                    "UPDATE locator_repairs SET state = 'PUBLISHED', updated_at = :now WHERE project_id = :p AND id = :id",
                    p(projectId)
                        .addValue("id", r.id().toString())
                        .addValue("now", Timestamp.from(clock.instant()))
                );
                changed++;
            } else if (FAILED_RUN.contains(state)) {
                String error =
                    "Regeneration " +
                    state.toLowerCase(java.util.Locale.ROOT) +
                    "; the repository keeps its validated version";
                try {
                    testCases.repointEvidence(
                        projectId,
                        r.testCaseId(),
                        r.candidateElementId(),
                        r.originalElementId(),
                        r.caseVersionAfter() == null
                            ? r.caseVersionBefore()
                            : r.caseVersionAfter(),
                        ACTOR,
                        "Reverted locator repair " + r.id()
                    );
                } catch (QaiException e) {
                    error +=
                        "; the case changed since, so its evidence was left as it is (" +
                        e.getMessage() +
                        ")";
                }
                jdbc.update(
                    "UPDATE locator_repairs SET state = 'FAILED', error = :error, updated_at = :now WHERE project_id = :p AND id = :id",
                    p(projectId)
                        .addValue("id", r.id().toString())
                        .addValue("error", clip(error, 1000))
                        .addValue("now", Timestamp.from(clock.instant()))
                );
                events.append(
                    EventDraft.of(
                        "maintenance.repair_failed",
                        projectId,
                        EventStage.VALIDATION,
                        EventSeverity.WARN,
                        "Locator repair " +
                            r.id() +
                            " was not published: " +
                            error
                    ).withMetadata(Map.of("repairId", r.id().toString()))
                );
                changed++;
            }
        }
        return changed;
    }

    /** Projects with repairs to follow (scheduled). */
    public List<UUID> projectsWithAppliedRepairs() {
        return jdbc
            .queryForList(
                "SELECT DISTINCT project_id FROM locator_repairs WHERE state = 'APPLIED' LIMIT 100",
                new MapSqlParameterSource(),
                String.class
            )
            .stream()
            .map(UUID::fromString)
            .toList();
    }

    // --- internals ----------------------------------------------------------------------------------------------

    /** Submits a deterministic regeneration; empty when another generation run is active (retried later). */
    private Optional<UUID> regenerate(
        UUID projectId,
        List<UUID> modules,
        String key
    ) {
        List<UUID> scope = modules.size() > 50 ? null : modules;
        try {
            return Optional.of(
                scriptRuns
                    .submitSystem(
                        projectId,
                        scope,
                        ACTOR,
                        key.length() > 128 ? key.substring(0, 128) : key
                    )
                    .id()
            );
        } catch (QaiException e) {
            if (e.code() == ErrorCode.CONFLICT) return Optional.empty();
            throw e;
        }
    }

    private Set<UUID> modulesOf(
        UUID projectId,
        java.util.Collection<UUID> caseIds
    ) {
        Set<UUID> out = new LinkedHashSet<>();
        if (caseIds.isEmpty()) return out;
        jdbc.query(
            "SELECT DISTINCT module_id FROM test_cases WHERE project_id = :p AND id IN (:ids) AND module_id IS NOT NULL",
            p(projectId).addValue(
                "ids",
                caseIds.stream().map(UUID::toString).toList()
            ),
            rs -> {
                out.add(UUID.fromString(rs.getString(1)));
            }
        );
        return out;
    }

    private UUID projectOf(UUID reportId) {
        return UUID.fromString(
            jdbc.queryForObject(
                "SELECT project_id FROM change_reports WHERE id = :id",
                new MapSqlParameterSource("id", reportId.toString()),
                String.class
            )
        );
    }

    private Repair repair(UUID projectId, UUID repairId) {
        List<Repair> rows = jdbc.query(
            REPAIR + "WHERE r.project_id = :p AND r.id = :id",
            p(projectId).addValue("id", repairId.toString()),
            this::repair
        );
        if (rows.isEmpty()) throw QaiException.notFound(
            "Locator repair",
            repairId
        );
        return rows.get(0);
    }

    private static final String REPAIR =
        "SELECT r.id, r.test_case_id, c.case_key, r.source, r.report_id, r.execution_test_id, r.page_id, r.original_element_id, " +
        "r.original_locator, r.candidate_element_id, r.candidate_locator, r.confidence, r.rationale, CAST(r.checks AS CHAR) checks, " +
        "r.state, r.case_version_before, r.case_version_after, r.script_run_id, r.error, r.decided_by, r.created_at, r.updated_at " +
        "FROM locator_repairs r JOIN test_cases c ON c.project_id = r.project_id AND c.id = r.test_case_id ";

    private Repair repair(ResultSet rs, int n) throws SQLException {
        int after = rs.getInt("case_version_after");
        boolean noAfter = rs.wasNull();
        return new Repair(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("test_case_id")),
            rs.getString("case_key"),
            rs.getString("source"),
            uuid(rs.getString("report_id")),
            uuid(rs.getString("execution_test_id")),
            uuid(rs.getString("page_id")),
            UUID.fromString(rs.getString("original_element_id")),
            rs.getString("original_locator"),
            UUID.fromString(rs.getString("candidate_element_id")),
            rs.getString("candidate_locator"),
            rs.getString("confidence"),
            rs.getString("rationale"),
            read(rs.getString("checks")),
            rs.getString("state"),
            rs.getInt("case_version_before"),
            noAfter ? null : after,
            uuid(rs.getString("script_run_id")),
            rs.getString("error"),
            rs.getString("decided_by"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at").toInstant()
        );
    }

    private List<String> read(String value) {
        try {
            return json.readValue(value, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored repair checks are unreadable",
                e
            );
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Maintenance data is not serialisable",
                e
            );
        }
    }

    static String clip(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }

    private static UUID uuid(String v) {
        return v == null ? null : UUID.fromString(v);
    }

    private static QaiException invalid(String message) {
        return new QaiException(ErrorCode.VALIDATION_FAILED, message);
    }

    static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }
}
