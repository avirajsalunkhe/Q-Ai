package com.qai.testcases;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.projects.ProjectService;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseStore.Existing;
import com.qai.testcases.TestCaseStore.SimilarCase;
import com.qai.testcases.TestCaseStore.Write;
import com.qai.testcases.TestCaseStore.Written;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Test case management for project members: detail, manual authoring with optimistic concurrency, lifecycle,
 * bulk actions, version history and comparison, evidence and near-duplicate review. Reading requires
 * generation.read; every change requires generation.run.
 */
@Service
public class TestCaseService {

    /** contract: test-case.schema.json (TestCase) */
    public record TestCaseView(
        UUID id,
        UUID projectId,
        String key,
        UUID moduleId,
        String modulePath,
        String status,
        String blockedReason,
        String source,
        int currentVersion,
        String fingerprint,
        String contentSha256,
        String basis,
        Content content,
        long scriptCount,
        List<SimilarCase> similar,
        Instant createdAt,
        Instant updatedAt
    ) {}

    /** contract: TestCaseVersion */
    public record VersionView(
        int version,
        Content content,
        String contentSha256,
        String fingerprint,
        String source,
        String changeNote,
        UUID generationJobId,
        String createdBy,
        Instant createdAt
    ) {}

    /** contract: FieldChange */
    public record FieldChange(String field, Object before, Object after) {}

    /** contract: VersionComparison */
    public record Comparison(
        UUID testCaseId,
        int from,
        int to,
        List<FieldChange> changes
    ) {}

    /** contract: TestCaseInput */
    public record Input(
        UUID moduleId,
        Content content,
        Integer baseVersion,
        String changeNote
    ) {}

    /** contract: StatusChange */
    public record StatusChange(String status, String reason) {}

    /** contract: BulkAction */
    public record BulkAction(
        List<UUID> ids,
        String action,
        String status,
        String reason,
        String priority,
        List<String> tags,
        UUID moduleId
    ) {}

    public record BulkItem(UUID id, boolean ok, String code, String message) {}

    /** contract: BulkResult */
    public record BulkResult(
        int succeeded,
        int failed,
        List<BulkItem> results
    ) {}

    /** One reference of the evidence viewer; missing when the referenced record no longer exists. */
    public record EvidenceItem(
        String kind,
        UUID id,
        String label,
        String detail,
        UUID artifactId,
        boolean missing
    ) {}

    private final TestCaseStore store;
    private final ModuleDirectory modules;
    private final ProjectAccess access;
    private final ProjectService projects;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final NamedParameterJdbcTemplate jdbc;

    public TestCaseService(
        TestCaseStore store,
        ModuleDirectory modules,
        ProjectAccess access,
        ProjectService projects,
        ProjectEventLog events,
        AuditService audit,
        NamedParameterJdbcTemplate jdbc
    ) {
        this.store = store;
        this.modules = modules;
        this.access = access;
        this.projects = projects;
        this.events = events;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    // --- reads -----------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public TestCaseView get(UUID projectId, UUID id) {
        access.require(projectId, Permission.GENERATION_READ);
        return view(projectId, id);
    }

    TestCaseView view(UUID projectId, UUID id) {
        MapSqlParameterSource p = TestCaseStore.params(projectId).addValue(
            "id",
            id.toString()
        );
        List<TestCaseView> found = jdbc.query(
            "SELECT id, case_key, module_id, status, blocked_reason, source, current_version, fingerprint, content_sha256, " +
                "basis, created_at, updated_at FROM test_cases WHERE project_id = :p AND id = :id",
            p,
            (rs, i) ->
                new TestCaseView(
                    id,
                    projectId,
                    rs.getString("case_key"),
                    TestCaseStore.uuid(rs.getString("module_id")),
                    null,
                    rs.getString("status"),
                    rs.getString("blocked_reason"),
                    rs.getString("source"),
                    rs.getInt("current_version"),
                    rs.getString("fingerprint"),
                    rs.getString("content_sha256"),
                    rs.getString("basis"),
                    null,
                    0,
                    List.of(),
                    rs.getTimestamp("created_at").toInstant(),
                    rs.getTimestamp("updated_at").toInstant()
                )
        );
        if (found.isEmpty()) throw QaiException.notFound("Test case", id);
        TestCaseView v = found.get(0);
        Content content = store.content(projectId, id, null).orElseThrow();
        Map<String, String> labels = new LinkedHashMap<>();
        for (EvidenceItem e : resolve(projectId, content.evidenceRefs()))
            labels.put(e.kind() + e.id(), e.label());
        List<Ref> refs = content
            .evidenceRefs()
            .stream()
            .map(r -> new Ref(r.kind(), r.id(), labels.get(r.kind() + r.id())))
            .toList();
        List<SimilarCase> similar = jdbc.query(
            "SELECT o.id, o.case_key, o.title, s.score FROM test_case_similarities s JOIN test_cases o ON o.project_id = s.project_id " +
                "AND o.id = CASE WHEN s.test_case_id = :id THEN s.similar_case_id ELSE s.test_case_id END " +
                "WHERE s.project_id = :p AND s.status = 'OPEN' AND (s.test_case_id = :id OR s.similar_case_id = :id) " +
                "ORDER BY s.score DESC LIMIT 20",
            p,
            (rs, i) ->
                new SimilarCase(
                    UUID.fromString(rs.getString(1)),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getDouble(4)
                )
        );
        return new TestCaseView(
            v.id(),
            projectId,
            v.key(),
            v.moduleId(),
            v.moduleId() == null
                ? null
                : modules.load(projectId).path(v.moduleId()),
            v.status(),
            v.blockedReason(),
            v.source(),
            v.currentVersion(),
            v.fingerprint(),
            v.contentSha256(),
            v.basis(),
            content.withEvidence(
                refs,
                content.steps(),
                content.expectedResults(),
                content.confidence(),
                content.assumptions()
            ),
            store.scriptCount(projectId, id),
            similar,
            v.createdAt(),
            v.updatedAt()
        );
    }

    @Transactional(readOnly = true)
    public List<VersionView> versions(UUID projectId, UUID id) {
        access.require(projectId, Permission.GENERATION_READ);
        requireCase(projectId, id);
        List<VersionView> out = new ArrayList<>();
        for (int n : jdbc.queryForList(
            "SELECT version_number FROM test_case_versions WHERE project_id = :p AND test_case_id = :id ORDER BY version_number DESC LIMIT 200",
            TestCaseStore.params(projectId).addValue("id", id.toString()),
            Integer.class
        )) {
            out.add(version(projectId, id, n));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public VersionView getVersion(UUID projectId, UUID id, int number) {
        access.require(projectId, Permission.GENERATION_READ);
        requireCase(projectId, id);
        return version(projectId, id, number);
    }

    private VersionView version(UUID projectId, UUID id, int number) {
        Content content = store
            .content(projectId, id, number)
            .orElseThrow(() ->
                QaiException.notFound("Test case version", number)
            );
        return jdbc
            .query(
                "SELECT content_sha256, fingerprint, source, change_note, generation_job_id, created_by, created_at " +
                    "FROM test_case_versions WHERE project_id = :p AND test_case_id = :id AND version_number = :n",
                TestCaseStore.params(projectId)
                    .addValue("id", id.toString())
                    .addValue("n", number),
                (rs, i) ->
                    new VersionView(
                        number,
                        content,
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        TestCaseStore.uuid(rs.getString(5)),
                        rs.getString(6),
                        rs.getTimestamp(7).toInstant()
                    )
            )
            .get(0);
    }

    /** Field-level differences between two versions of one case. */
    @Transactional(readOnly = true)
    public Comparison compare(UUID projectId, UUID id, int from, int to) {
        access.require(projectId, Permission.GENERATION_READ);
        requireCase(projectId, id);
        Content a = store
            .content(projectId, id, from)
            .orElseThrow(() ->
                QaiException.notFound("Test case version", from)
            );
        Content b = store
            .content(projectId, id, to)
            .orElseThrow(() -> QaiException.notFound("Test case version", to));
        return new Comparison(id, from, to, diff(a, b));
    }

    /** Field-level differences (order follows the contract's field order). Used by comparison and import preview. */
    public static List<FieldChange> diff(Content a, Content b) {
        List<FieldChange> out = new ArrayList<>();
        for (var component : Content.class.getRecordComponents()) {
            try {
                Object x = component.getAccessor().invoke(a);
                Object y = component.getAccessor().invoke(b);
                if (!Objects.equals(x, y)) out.add(
                    new FieldChange(component.getName(), x, y)
                );
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        return out;
    }

    /** The evidence viewer: every reference of the current version resolved to what it points at. */
    @Transactional(readOnly = true)
    public List<EvidenceItem> evidence(UUID projectId, UUID id) {
        access.require(projectId, Permission.GENERATION_READ);
        requireCase(projectId, id);
        Content c = store.content(projectId, id, null).orElseThrow();
        return resolve(projectId, c.evidenceRefs());
    }

    List<EvidenceItem> resolve(UUID projectId, List<Ref> refs) {
        List<EvidenceItem> out = new ArrayList<>();
        for (Ref r : refs) {
            MapSqlParameterSource p = TestCaseStore.params(projectId).addValue(
                "id",
                r.id().toString()
            );
            String sql = switch (r.kind()) {
                case "PAGE" -> "SELECT COALESCE(NULLIF(title, ''), route_key) l, route_key d, NULL a FROM application_pages WHERE project_id = :p AND id = :id";
                case "UI_ELEMENT" -> "SELECT CONCAT(kind, ': ', name) l, locator d, NULL a FROM ui_elements WHERE project_id = :p AND id = :id";
                case "API_ENDPOINT" -> "SELECT CONCAT(method, ' ', route) l, CAST(statuses AS CHAR) d, NULL a FROM api_endpoints WHERE project_id = :p AND id = :id";
                case "EVIDENCE" -> "SELECT kind l, LEFT(summary, 300) d, artifact_id a FROM exploration_evidence WHERE project_id = :p AND id = :id";
                case "REQUIREMENT" -> "SELECT CONCAT(req_key, ' ', title) l, CONCAT(kind, ' · ', status) d, NULL a FROM requirements WHERE project_id = :p AND id = :id";
                case "MODULE" -> "SELECT name l, slug d, NULL a FROM application_modules WHERE project_id = :p AND id = :id";
                case "TEST_CASE" -> "SELECT CONCAT(case_key, ' ', title) l, status d, NULL a FROM test_cases WHERE project_id = :p AND id = :id";
                default -> null;
            };
            List<EvidenceItem> found =
                sql == null
                    ? List.of()
                    : jdbc.query(sql, p, (rs, i) ->
                          new EvidenceItem(
                              r.kind(),
                              r.id(),
                              clip(rs.getString("l")),
                              clip(rs.getString("d")),
                              TestCaseStore.uuid(rs.getString("a")),
                              false
                          )
                      );
            out.add(
                found.isEmpty()
                    ? new EvidenceItem(
                          r.kind(),
                          r.id(),
                          r.kind() + " (no longer available)",
                          null,
                          null,
                          true
                      )
                    : found.get(0)
            );
        }
        return out;
    }

    // --- authoring -------------------------------------------------------------------------------------------------

    @Transactional
    public TestCaseView create(UUID projectId, Input in) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.GENERATION_RUN
        );
        projects.requireActive(projectId);
        Content c = prepare(projectId, in);
        store.lock(projectId);
        String fp = TestCaseRules.fingerprint(c);
        store.findScenario(projectId, in.moduleId(), fp).ifPresent(e -> {
            throw duplicate(e);
        });
        Written w = store.insert(
            projectId,
            new Write(
                in.moduleId(),
                c,
                "MANUAL",
                user.userId().toString(),
                in.changeNote(),
                null
            )
        );
        flag(projectId, w.id(), in.moduleId(), c);
        record(
            user,
            "testcase.create",
            w,
            projectId,
            "testcase.created",
            "Test case " + w.key() + " created"
        );
        return view(projectId, w.id());
    }

    @Transactional
    public TestCaseView update(UUID projectId, UUID id, Input in) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.GENERATION_RUN
        );
        projects.requireActive(projectId);
        if (in.baseVersion() == null) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "baseVersion is required to edit a test case"
            );
        }
        Content c = prepare(projectId, in);
        store.lock(projectId);
        Existing e = store
            .find(projectId, id)
            .orElseThrow(() -> QaiException.notFound("Test case", id));
        if (e.currentVersion() != in.baseVersion()) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "The test case is at version " +
                    e.currentVersion() +
                    "; reload it before saving"
            );
        }
        if ("ARCHIVED".equals(e.status())) throw new QaiException(
            ErrorCode.CONFLICT,
            "Archived test cases cannot be edited"
        );
        store
            .findScenario(
                projectId,
                in.moduleId(),
                TestCaseRules.fingerprint(c)
            )
            .filter(other -> !other.id().equals(id))
            .ifPresent(other -> {
                throw duplicate(other);
            });
        Written w = store.update(
            projectId,
            e,
            new Write(
                in.moduleId(),
                c,
                "MANUAL",
                user.userId().toString(),
                in.changeNote(),
                null
            )
        );
        if (w.kind() == TestCaseStore.Kind.UPDATED) {
            flag(projectId, id, in.moduleId(), c);
            record(
                user,
                "testcase.update",
                w,
                projectId,
                "testcase.updated",
                "Test case " +
                    w.key() +
                    " updated to version " +
                    w.version() +
                    (TestCaseRules.reviewed(e.status())
                        ? " (back to DRAFT for re-validation)"
                        : "")
            );
        }
        return view(projectId, id);
    }

    private Content prepare(UUID projectId, Input in) {
        if (in.content() == null) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "content is required"
        );
        if (
            in.moduleId() != null && !modules.exists(projectId, in.moduleId())
        ) {
            throw QaiException.notFound("Module", in.moduleId());
        }
        Content c = TestCaseRules.normalize(in.content(), "DOCUMENTED");
        List<String> errors = new ArrayList<>(TestCaseRules.validate(c));
        errors.addAll(unknownRefs(projectId, c.evidenceRefs()));
        if (!errors.isEmpty()) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            String.join("; ", errors.subList(0, Math.min(10, errors.size())))
        );
        return c;
    }

    /** References that do not exist in this project (a person may only cite real evidence). */
    public List<String> unknownRefs(UUID projectId, List<Ref> refs) {
        List<String> out = new ArrayList<>();
        for (EvidenceItem e : resolve(projectId, refs)) {
            if (e.missing()) out.add(
                "evidenceRefs: " +
                    e.kind() +
                    " " +
                    e.id() +
                    " does not exist in this project"
            );
        }
        return out;
    }

    private void flag(UUID projectId, UUID id, UUID moduleId, Content c) {
        store.flagSimilar(
            projectId,
            id,
            store.similar(projectId, moduleId, c, id, TestCaseRules.SIMILAR)
        );
    }

    private static QaiException duplicate(Existing e) {
        return new QaiException(
            ErrorCode.CONFLICT,
            "This scenario already exists in the module as " +
                e.key() +
                " (same intent, preconditions, actions and expected results)"
        );
    }

    // --- lifecycle and bulk ----------------------------------------------------------------------------------------

    @Transactional
    public TestCaseView changeStatus(
        UUID projectId,
        UUID id,
        StatusChange change
    ) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.GENERATION_RUN
        );
        projects.requireActive(projectId);
        store.lock(projectId);
        applyStatus(projectId, id, change.status(), change.reason(), user);
        return view(projectId, id);
    }

    private void applyStatus(
        UUID projectId,
        UUID id,
        String status,
        String reason,
        QaiPrincipal user
    ) {
        if (status == null || !TestCaseModel.STATUSES.contains(status)) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "status must be one of " + TestCaseModel.STATUSES
            );
        }
        Existing e = store
            .find(projectId, id)
            .orElseThrow(() -> QaiException.notFound("Test case", id));
        Content c = store.content(projectId, id, null).orElseThrow();
        List<String> problems = TestCaseRules.transition(
            e.status(),
            status,
            c,
            store.scriptCount(projectId, id),
            reason
        );
        if (!problems.isEmpty()) {
            throw new QaiException(
                ErrorCode.INVALID_STATE_TRANSITION,
                String.join("; ", problems)
            );
        }
        if (e.status().equals(status)) return;
        store.setStatus(
            projectId,
            id,
            status,
            reason == null ? null : TestCaseStore.clip(reason.strip(), 500)
        );
        audit.record(
            Actor.user(user.userId()),
            "testcase.status",
            "test_case",
            id.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("from", e.status(), "to", status)
        );
        events.append(
            EventDraft.of(
                "testcase.status_changed",
                projectId,
                EventStage.TEST_DESIGN,
                "BLOCKED".equals(status)
                    ? EventSeverity.WARN
                    : EventSeverity.INFO,
                "Test case " + e.key() + ": " + e.status() + " → " + status
            ).withMetadata(
                Map.of(
                    "testCaseId",
                    id.toString(),
                    "from",
                    e.status(),
                    "to",
                    status
                )
            )
        );
    }

    /**
     * Called by the execution runtime after a run has finalized (never through the API): READY_FOR_AUTOMATION cases
     * whose tests passed in that run (final outcome PASSED or FLAKY on every browser) become AUTOMATED. Cases in any
     * other state, or that no longer meet the automation requirements, are left as they are.
     *
     * @return the number of cases marked AUTOMATED
     */
    @Transactional
    public int markAutomated(
        UUID projectId,
        java.util.Collection<UUID> caseIds,
        UUID runId
    ) {
        if (caseIds.isEmpty()) return 0;
        store.lock(projectId);
        int marked = 0;
        for (UUID id : caseIds) {
            Existing e = store.find(projectId, id).orElse(null);
            if (e == null || !"READY_FOR_AUTOMATION".equals(e.status())) continue;
            Content c = store.content(projectId, id, null).orElse(null);
            if (
                c == null ||
                !TestCaseRules.transition(
                    e.status(),
                    "AUTOMATED",
                    c,
                    store.scriptCount(projectId, id),
                    null
                ).isEmpty()
            ) continue;
            store.setStatus(projectId, id, "AUTOMATED", null);
            audit.record(
                Actor.system("execution:" + runId),
                "testcase.status",
                "test_case",
                id.toString(),
                projectId,
                Outcome.SUCCESS,
                Map.of(
                    "from",
                    e.status(),
                    "to",
                    "AUTOMATED",
                    "runId",
                    runId.toString()
                )
            );
            events.append(
                EventDraft.of(
                    "testcase.status_changed",
                    projectId,
                    EventStage.TEST_DESIGN,
                    EventSeverity.INFO,
                    "Test case " +
                        e.key() +
                        ": " +
                        e.status() +
                        " → AUTOMATED (its script passed in a run)"
                )
                    .withRun(runId)
                    .withMetadata(
                        Map.of(
                            "testCaseId",
                            id.toString(),
                            "from",
                            e.status(),
                            "to",
                            "AUTOMATED"
                        )
                    )
            );
            marked++;
        }
        return marked;
    }

    /** The result of re-pointing a case's evidence: the version before and the new version. */
    public record Repointed(UUID caseId, String key, UUID moduleId, int versionBefore, int versionAfter) {}

    /**
     * Maintenance (locator repair): a new version whose only difference is that one UI element reference moves to
     * an equivalent element. Steps, expected results and every other field are unchanged (enforced), the status is
     * kept, and earlier versions stay in history. Callers check access.
     */
    @Transactional
    public Repointed repointEvidence(
        UUID projectId,
        UUID caseId,
        UUID fromElement,
        UUID toElement,
        int expectedVersion,
        String actor,
        String note
    ) {
        store.lock(projectId);
        Existing e = store
            .find(projectId, caseId)
            .orElseThrow(() -> QaiException.notFound("Test case", caseId));
        if ("ARCHIVED".equals(e.status())) throw new QaiException(
            ErrorCode.CONFLICT,
            "Archived test cases are not repaired"
        );
        if (e.currentVersion() != expectedVersion) throw new QaiException(
            ErrorCode.CONFLICT,
            "Test case " + e.key() + " changed since the repair was proposed (version " + e.currentVersion() + ")"
        );
        Content c = store
            .content(projectId, caseId, null)
            .orElseThrow(() -> QaiException.notFound("Test case", caseId));
        List<Ref> refs = c.evidenceRefs() == null ? List.of() : c.evidenceRefs();
        List<Ref> moved = new ArrayList<>();
        boolean found = false;
        for (Ref r : refs) {
            if ("UI_ELEMENT".equals(r.kind()) && fromElement.equals(r.id())) {
                found = true;
                Ref replacement = new Ref("UI_ELEMENT", toElement, r.label());
                if (!moved.contains(replacement)) moved.add(replacement);
            } else if (!moved.contains(r)) moved.add(r);
        }
        if (!found) throw new QaiException(
            ErrorCode.CONFLICT,
            "Test case " + e.key() + " no longer cites the element being repaired"
        );
        List<String> unknown = unknownRefs(projectId, moved);
        if (!unknown.isEmpty()) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            String.join("; ", unknown)
        );
        Content repaired = c.withEvidenceRefs(moved);
        // Never weaken a test: nothing but the evidence references may differ.
        for (FieldChange f : diff(c, repaired)) if (!"evidenceRefs".equals(f.field())) throw new IllegalStateException(
            "A locator repair must not change " + f.field()
        );
        Written w = store.update(
            projectId,
            e,
            new Write(e.moduleId(), repaired, "MAINTENANCE", actor, clip(note), null),
            true
        );
        audit.record(
            Actor.system(actor),
            "testcase.repair",
            "test_case",
            caseId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of(
                "key",
                e.key(),
                "from",
                fromElement.toString(),
                "to",
                toElement.toString(),
                "version",
                w.version()
            )
        );
        events.append(
            EventDraft.of(
                "testcase.updated",
                projectId,
                EventStage.TEST_DESIGN,
                EventSeverity.INFO,
                "Test case " + e.key() + ": evidence re-pointed to an equivalent element (version " + w.version() + ")"
            ).withMetadata(
                Map.of("testCaseId", caseId.toString(), "key", e.key(), "version", w.version())
            )
        );
        return new Repointed(caseId, e.key(), e.moduleId(), e.currentVersion(), w.version());
    }

    /** Applies one action to many cases; each case succeeds or fails on its own (all-or-nothing per case). */
    @Transactional
    public BulkResult bulk(UUID projectId, BulkAction a) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.GENERATION_RUN
        );
        projects.requireActive(projectId);
        if (a.ids() == null || a.ids().isEmpty() || a.ids().size() > 500) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "ids: between 1 and 500 test cases"
            );
        }
        if (
            "MOVE_MODULE".equals(a.action()) &&
            a.moduleId() != null &&
            !modules.exists(projectId, a.moduleId())
        ) {
            throw QaiException.notFound("Module", a.moduleId());
        }
        store.lock(projectId);
        List<BulkItem> results = new ArrayList<>();
        for (UUID id : new LinkedHashSet<>(a.ids())) {
            try {
                bulkOne(projectId, id, a, user);
                results.add(new BulkItem(id, true, null, null));
            } catch (QaiException ex) {
                results.add(
                    new BulkItem(id, false, ex.code().name(), ex.getMessage())
                );
            }
        }
        int ok = (int) results.stream().filter(BulkItem::ok).count();
        events.append(
            EventDraft.of(
                "testcase.bulk_updated",
                projectId,
                EventStage.TEST_DESIGN,
                ok == results.size() ? EventSeverity.INFO : EventSeverity.WARN,
                "Bulk " +
                    a.action() +
                    ": " +
                    ok +
                    " of " +
                    results.size() +
                    " test cases changed"
            ).withMetadata(
                Map.of(
                    "action",
                    String.valueOf(a.action()),
                    "succeeded",
                    ok,
                    "failed",
                    results.size() - ok
                )
            )
        );
        return new BulkResult(ok, results.size() - ok, results);
    }

    private void bulkOne(
        UUID projectId,
        UUID id,
        BulkAction a,
        QaiPrincipal user
    ) {
        Existing e = store
            .find(projectId, id)
            .orElseThrow(() -> QaiException.notFound("Test case", id));
        if (a.action() == null) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "action is required"
        );
        if ("SET_STATUS".equals(a.action())) {
            applyStatus(projectId, id, a.status(), a.reason(), user);
            return;
        }
        if ("ARCHIVED".equals(e.status())) throw new QaiException(
            ErrorCode.CONFLICT,
            "Archived test cases cannot be edited"
        );
        Content c = store.content(projectId, id, null).orElseThrow();
        UUID moduleId = e.moduleId();
        String note;
        switch (a.action()) {
            case "SET_PRIORITY" -> {
                if (
                    a.priority() == null ||
                    !TestCaseModel.PRIORITIES.contains(a.priority())
                ) {
                    throw new QaiException(
                        ErrorCode.VALIDATION_FAILED,
                        "priority must be P0–P3"
                    );
                }
                c = c.withPriority(a.priority());
                note = "Priority set to " + a.priority();
            }
            case "ADD_TAGS", "REMOVE_TAGS" -> {
                Set<String> tags = new LinkedHashSet<>(c.tags());
                List<String> given = a.tags() == null ? List.of() : a.tags();
                if ("ADD_TAGS".equals(a.action())) tags.addAll(given);
                else given.forEach(tags::remove);
                c = c.withTags(new ArrayList<>(tags));
                note =
                    ("ADD_TAGS".equals(a.action())
                        ? "Tags added: "
                        : "Tags removed: ") + String.join(", ", given);
            }
            case "MOVE_MODULE" -> {
                moduleId = a.moduleId();
                note = "Moved to another module";
                store
                    .findScenario(
                        projectId,
                        moduleId,
                        TestCaseRules.fingerprint(c)
                    )
                    .filter(other -> !other.id().equals(id))
                    .ifPresent(other -> {
                        throw duplicate(other);
                    });
            }
            default -> throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Unknown bulk action " + a.action()
            );
        }
        c = TestCaseRules.normalize(c, "DOCUMENTED");
        List<String> errors = TestCaseRules.validate(c);
        if (!errors.isEmpty()) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            String.join("; ", errors)
        );
        store.update(
            projectId,
            e,
            new Write(
                moduleId,
                c,
                "MANUAL",
                user.userId().toString(),
                note,
                null
            )
        );
    }

    @Transactional
    public void dismissSimilar(UUID projectId, UUID id, UUID other) {
        access.require(projectId, Permission.GENERATION_RUN);
        String a = id.toString();
        String b = other.toString();
        int n = jdbc.update(
            "UPDATE test_case_similarities SET status = 'DISMISSED' WHERE project_id = :p AND test_case_id = :a AND similar_case_id = :b",
            TestCaseStore.params(projectId)
                .addValue("a", a.compareTo(b) < 0 ? a : b)
                .addValue("b", a.compareTo(b) < 0 ? b : a)
        );
        if (n == 0) throw QaiException.notFound("Possible duplicate", other);
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    private void requireCase(UUID projectId, UUID id) {
        if (store.find(projectId, id).isEmpty()) throw QaiException.notFound(
            "Test case",
            id
        );
    }

    private void record(
        QaiPrincipal user,
        String action,
        Written w,
        UUID projectId,
        String eventType,
        String message
    ) {
        audit.record(
            Actor.user(user.userId()),
            action,
            "test_case",
            w.id().toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("key", w.key(), "version", w.version())
        );
        events.append(
            EventDraft.of(
                eventType,
                projectId,
                EventStage.TEST_DESIGN,
                EventSeverity.INFO,
                message
            ).withMetadata(
                Map.of(
                    "testCaseId",
                    w.id().toString(),
                    "key",
                    w.key(),
                    "version",
                    w.version()
                )
            )
        );
    }

    private static String clip(String s) {
        return s == null ? null : s.length() > 300 ? s.substring(0, 300) : s;
    }
}
