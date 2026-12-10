package com.qai.generation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import com.qai.generation.GenerationService.Policy;
import com.qai.generation.GenerationService.Totals;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import com.qai.testcases.ModuleDirectory;
import com.qai.testcases.ModuleDirectory.Modules;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseRules;
import com.qai.testcases.TestCaseStore;
import com.qai.testcases.TestCaseStore.Existing;
import com.qai.testcases.TestCaseStore.SimilarCase;
import com.qai.testcases.TestCaseStore.Write;
import com.qai.testcases.TestCaseStore.Written;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
 * Lease-bound runtime of generation.test-cases for the AI engine: the bounded evidence pack a job works from and
 * the deterministic processing of submitted drafts (schema validation, evidence validation, scenario identity,
 * near-duplicate check, generation policy, persistence with stable ids and versions). The worker never decides
 * whether a draft becomes a test case; this service does, the same way for every run.
 */
@Service
public class GenerationRuntimeService {

    static final int MAX_MODULES = 500;
    static final int MAX_PAGES = 300;
    static final int MAX_ELEMENTS = 1500;
    static final int MAX_ENDPOINTS = 300;
    static final int MAX_REQUIREMENTS = 500;
    static final int MAX_CASES = 500;
    /** A new draft at least this similar to a live case in its module is held for review instead of created. */
    static final double NEAR_DUPLICATE = 0.9;

    public record Draft(UUID moduleId, String agent, Content content) {}

    public record DraftBatch(List<Draft> drafts) {}

    /** contract: DraftOutcome */
    public record Outcome(
        int index,
        String status,
        String reasonCode,
        UUID resultId,
        UUID testCaseId,
        String testCaseKey,
        UUID similarCaseId
    ) {}

    /** contract: DraftBatchResult */
    public record BatchResult(List<Outcome> outcomes, Totals totals) {}

    private final JobService jobs;
    private final GenerationService generation;
    private final TestCaseStore store;
    private final ModuleDirectory modules;
    private final ProjectEventLog events;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public GenerationRuntimeService(
        JobService jobs,
        GenerationService generation,
        TestCaseStore store,
        ModuleDirectory modules,
        ProjectEventLog events,
        NamedParameterJdbcTemplate jdbc,
        ObjectMapper json,
        Clock clock
    ) {
        this.jobs = jobs;
        this.generation = generation;
        this.store = store;
        this.modules = modules;
        this.events = events;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /** The running generation job leased by this worker; 409 LEASE_NOT_HELD otherwise. */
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
        if (
            !held ||
            !GenerationService.JOB_TYPE.equals(job.type()) ||
            job.projectId() == null
        ) {
            throw new QaiException(ErrorCode.LEASE_NOT_HELD, "Lease not held");
        }
        return job;
    }

    // --- context ---------------------------------------------------------------------------------------------------

    /** The bounded evidence pack (contract: GenerationContext). All of it is untrusted data for the agents. */
    @Transactional(readOnly = true)
    public Map<String, Object> context(JobView job) {
        UUID projectId = job.projectId();
        Map<String, Object> payload =
            job.payload() == null ? Map.of() : job.payload();
        Map<?, ?> sources =
            payload.get("sources") instanceof Map<?, ?> m ? m : Map.of();
        Policy policy = generation.policyOf(projectId);
        Object requested = payload.get("maxCases");
        int maxCases = Math.min(
            policy.maxCasesPerRun(),
            requested instanceof Number n
                ? n.intValue()
                : policy.maxCasesPerRun()
        );
        boolean truncated = false;
        Modules mods = modules.load(projectId);

        List<String> scope = new ArrayList<>();
        if (payload.get("moduleIds") instanceof List<?> ids) {
            for (Object id : ids) {
                String root = mods.path(UUID.fromString(String.valueOf(id)));
                scope.add(String.valueOf(id));
                if (root != null) mods.paths().forEach((m, path) -> {
                    if (path.startsWith(root + "/")) scope.add(m.toString());
                });
            }
        }
        MapSqlParameterSource p = GenerationService.p(projectId);

        List<Map<String, Object>> moduleList = new ArrayList<>();
        jdbc.query(
            "SELECT id, name, parent_module_id FROM application_modules WHERE project_id = :p AND merged_into_id IS NULL " +
                "ORDER BY name LIMIT " +
                (MAX_MODULES + 1),
            p,
            rs -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getString(1));
                m.put("name", rs.getString(2));
                m.put("path", mods.path(UUID.fromString(rs.getString(1))));
                if (rs.getString(3) != null) m.put("parentId", rs.getString(3));
                moduleList.add(m);
            }
        );
        if (moduleList.size() > MAX_MODULES) {
            moduleList.remove(MAX_MODULES);
            truncated = true;
        }

        List<Map<String, Object>> pages = new ArrayList<>();
        List<Map<String, Object>> elements = new ArrayList<>();
        List<Map<String, Object>> endpoints = new ArrayList<>();
        if (!Boolean.FALSE.equals(sources.get("exploration"))) {
            StringBuilder where = new StringBuilder("WHERE pg.project_id = :p");
            if (!scope.isEmpty()) {
                where.append(" AND pg.module_id IN (:scope)");
                p.addValue("scope", scope);
            }
            if (sources.get("explorationJobId") != null) {
                where.append(" AND pg.last_exploration_id = :x");
                p.addValue(
                    "x",
                    String.valueOf(sources.get("explorationJobId"))
                );
            }
            if (sources.get("url") instanceof String url && !url.isBlank()) {
                where.append(" AND pg.url LIKE :url");
                p.addValue(
                    "url",
                    url
                        .strip()
                        .replace("\\", "\\\\")
                        .replace("%", "\\%")
                        .replace("_", "\\_") + "%"
                );
            }
            Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
            jdbc.query(
                "SELECT pg.id, pg.module_id, pg.route_key, pg.title, CAST(pg.headings AS CHAR) headings, " +
                    "CAST(pg.breadcrumbs AS CHAR) crumbs FROM application_pages pg " +
                    where +
                    " ORDER BY pg.route_key LIMIT " +
                    (MAX_PAGES + 1),
                p,
                rs -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    if (rs.getString("module_id") != null) m.put(
                        "moduleId",
                        rs.getString("module_id")
                    );
                    m.put("routeKey", rs.getString("route_key"));
                    m.put(
                        "title",
                        rs.getString("title") == null
                            ? ""
                            : rs.getString("title")
                    );
                    m.put(
                        "headings",
                        strings(rs.getString("headings"), "text")
                    );
                    m.put(
                        "breadcrumbs",
                        strings(rs.getString("crumbs"), "name")
                    );
                    m.put("access", new ArrayList<Map<String, Object>>());
                    byId.put(rs.getString("id"), m);
                }
            );
            if (byId.size() > MAX_PAGES) {
                byId.remove(new ArrayList<>(byId.keySet()).get(MAX_PAGES));
                truncated = true;
            }
            pages.addAll(byId.values());
            if (!byId.isEmpty()) {
                MapSqlParameterSource pp = GenerationService.p(
                    projectId
                ).addValue("ids", new ArrayList<>(byId.keySet()));
                jdbc.query(
                    "SELECT page_id, app_role, access, http_status FROM page_access WHERE project_id = :p AND page_id IN (:ids) " +
                        "ORDER BY page_id, app_role",
                    pp,
                    rs -> {
                        Map<String, Object> a = new LinkedHashMap<>();
                        a.put(
                            "role",
                            rs.getString("app_role") == null ||
                                rs.getString("app_role").isEmpty()
                                ? "anonymous"
                                : rs.getString("app_role")
                        );
                        a.put("access", rs.getString("access"));
                        int status = rs.getInt("http_status");
                        if (!rs.wasNull()) a.put("httpStatus", status);
                        @SuppressWarnings("unchecked")
                        List<Map<String, Object>> list = (List<
                            Map<String, Object>
                        >) byId.get(rs.getString("page_id")).get("access");
                        list.add(a);
                    }
                );
                jdbc.query(
                    "SELECT id, page_id, kind, role, name, locator, CAST(attributes AS CHAR) attrs, revealed_by, safety " +
                        "FROM ui_elements WHERE project_id = :p AND page_id IN (:ids) AND kind NOT IN ('HEADING', 'BREADCRUMB') " +
                        "ORDER BY FIELD(kind, 'FORM', 'INPUT', 'SELECT', 'TEXTAREA', 'BUTTON', 'TAB', 'ACCORDION', 'DIALOG', " +
                        "'TABLE', 'FILTER', 'PAGINATION', 'MENU', 'LINK', 'NAVIGATION'), page_id, name LIMIT " +
                        (MAX_ELEMENTS + 1),
                    pp,
                    rs -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", rs.getString("id"));
                        m.put("pageId", rs.getString("page_id"));
                        m.put("kind", rs.getString("kind"));
                        if (rs.getString("role") != null) m.put(
                            "role",
                            rs.getString("role")
                        );
                        m.put("name", rs.getString("name"));
                        m.put("locator", rs.getString("locator"));
                        if (rs.getString("attrs") != null) m.put(
                            "attributes",
                            map(rs.getString("attrs"))
                        );
                        if (rs.getString("revealed_by") != null) m.put(
                            "revealedBy",
                            rs.getString("revealed_by")
                        );
                        if (rs.getString("safety") != null) m.put(
                            "safety",
                            rs.getString("safety")
                        );
                        elements.add(m);
                    }
                );
                if (elements.size() > MAX_ELEMENTS) {
                    elements.remove(MAX_ELEMENTS);
                    truncated = true;
                }
            }
            // Endpoints the selected pages called (all endpoints of the project when no scope was given).
            boolean scoped =
                !scope.isEmpty() ||
                sources.get("explorationJobId") != null ||
                sources.get("url") != null;
            Map<String, List<String>> callers = new HashMap<>();
            if (!byId.isEmpty()) {
                jdbc.query(
                    "SELECT from_ref, to_ref FROM graph_edges WHERE project_id = :p AND relation = 'CALLS' AND from_ref IN (:ids)",
                    GenerationService.p(projectId).addValue(
                        "ids",
                        new ArrayList<>(byId.keySet())
                    ),
                    rs -> {
                        callers
                            .computeIfAbsent(rs.getString(2), k ->
                                new ArrayList<>()
                            )
                            .add(rs.getString(1));
                    }
                );
            }
            if (!scoped || !callers.isEmpty()) {
                MapSqlParameterSource ep = GenerationService.p(projectId);
                String filter = "";
                if (scoped) {
                    filter = " AND id IN (:eids)";
                    ep.addValue("eids", new ArrayList<>(callers.keySet()));
                }
                jdbc.query(
                    "SELECT id, method, route, CAST(statuses AS CHAR) statuses, content_type, CAST(response_shape AS CHAR) shape, " +
                        "blocked FROM api_endpoints WHERE project_id = :p" +
                        filter +
                        " ORDER BY route, method LIMIT " +
                        (MAX_ENDPOINTS + 1),
                    ep,
                    rs -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", rs.getString("id"));
                        m.put("method", rs.getString("method"));
                        m.put("route", rs.getString("route"));
                        m.put("statuses", read(rs.getString("statuses")));
                        if (rs.getString("content_type") != null) m.put(
                            "contentType",
                            rs.getString("content_type")
                        );
                        if (rs.getString("shape") != null) m.put(
                            "responseShape",
                            read(rs.getString("shape"))
                        );
                        m.put("blocked", rs.getBoolean("blocked"));
                        List<String> from = callers.get(rs.getString("id"));
                        if (from != null) m.put("pageIds", from);
                        endpoints.add(m);
                    }
                );
                if (endpoints.size() > MAX_ENDPOINTS) {
                    endpoints.remove(MAX_ENDPOINTS);
                    truncated = true;
                }
            }
        }

        // Requirements: approved ones only (proposed business rules are never used).
        List<Map<String, Object>> requirements = new ArrayList<>();
        StringBuilder rq = new StringBuilder();
        MapSqlParameterSource rp = GenerationService.p(projectId);
        if (Boolean.TRUE.equals(sources.get("allRequirements"))) rq.append(
            "1 = 1"
        );
        else {
            List<String> parts = new ArrayList<>();
            if (
                sources.get("requirementSourceIds") instanceof List<?> l &&
                !l.isEmpty()
            ) {
                parts.add("source_id IN (:srcs)");
                rp.addValue("srcs", l.stream().map(String::valueOf).toList());
            }
            if (
                sources.get("requirementIds") instanceof List<?> l &&
                !l.isEmpty()
            ) {
                parts.add("id IN (:rids)");
                rp.addValue("rids", l.stream().map(String::valueOf).toList());
            }
            rq.append(
                parts.isEmpty()
                    ? "1 = 0"
                    : "(" + String.join(" OR ", parts) + ")"
            );
        }
        jdbc.query(
            "SELECT id, req_key, kind, title, body, status, module_id, parent_id, external_ref FROM requirements " +
                "WHERE project_id = :p AND status = 'APPROVED' AND " +
                rq +
                " ORDER BY CAST(SUBSTRING(req_key, 5) AS UNSIGNED) LIMIT " +
                (MAX_REQUIREMENTS + 1),
            rp,
            rs -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getString("id"));
                m.put("key", rs.getString("req_key"));
                m.put("kind", rs.getString("kind"));
                m.put("title", rs.getString("title"));
                if (rs.getString("body") != null) m.put(
                    "body",
                    rs.getString("body")
                );
                m.put("status", rs.getString("status"));
                if (rs.getString("module_id") != null) m.put(
                    "moduleId",
                    rs.getString("module_id")
                );
                if (rs.getString("parent_id") != null) m.put(
                    "parentId",
                    rs.getString("parent_id")
                );
                if (rs.getString("external_ref") != null) m.put(
                    "externalRef",
                    rs.getString("external_ref")
                );
                requirements.add(m);
            }
        );
        if (requirements.size() > MAX_REQUIREMENTS) {
            requirements.remove(MAX_REQUIREMENTS);
            truncated = true;
        }

        List<Map<String, Object>> cases = new ArrayList<>();
        if (!Boolean.FALSE.equals(sources.get("existingTestCases"))) {
            MapSqlParameterSource cp = GenerationService.p(projectId);
            String filter = "";
            if (!scope.isEmpty()) {
                filter = " AND module_id IN (:scope)";
                cp.addValue("scope", scope);
            }
            jdbc.query(
                "SELECT id, case_key, module_id, title, category, subcategory, status FROM test_cases WHERE project_id = :p " +
                    "AND status <> 'ARCHIVED'" +
                    filter +
                    " ORDER BY updated_at DESC LIMIT " +
                    (MAX_CASES + 1),
                cp,
                rs -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("key", rs.getString("case_key"));
                    if (rs.getString("module_id") != null) m.put(
                        "moduleId",
                        rs.getString("module_id")
                    );
                    m.put("title", rs.getString("title"));
                    if (rs.getString("category") != null) m.put(
                        "category",
                        rs.getString("category")
                    );
                    if (rs.getString("subcategory") != null) m.put(
                        "subcategory",
                        rs.getString("subcategory")
                    );
                    m.put("status", rs.getString("status"));
                    cases.add(m);
                }
            );
            if (cases.size() > MAX_CASES) {
                cases.remove(MAX_CASES);
                truncated = true;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobId", job.id().toString());
        out.put("request", payload);
        out.put("maxCases", Math.max(1, maxCases));
        out.put("modules", moduleList);
        out.put("pages", pages);
        out.put("elements", elements);
        out.put("endpoints", endpoints);
        out.put("requirements", requirements);
        out.put("testCases", cases);
        out.put("truncated", truncated);
        return out;
    }

    // --- drafts ----------------------------------------------------------------------------------------------------

    @Transactional
    public BatchResult submit(JobView job, List<Draft> drafts) {
        UUID projectId = job.projectId();
        if (drafts == null || drafts.size() > 100) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "drafts: at most 100 per batch"
        );
        store.lock(projectId);
        Policy policy = generation.policyOf(projectId);
        Object requested =
            job.payload() == null ? null : job.payload().get("maxCases");
        int maxCases = Math.min(
            policy.maxCasesPerRun(),
            requested instanceof Number n
                ? n.intValue()
                : policy.maxCasesPerRun()
        );
        Long counted = jdbc.queryForObject(
            "SELECT COUNT(*) FROM generation_results WHERE project_id = :p AND generation_job_id = :j AND status IN ('ACCEPTED', 'PROPOSED')",
            GenerationService.p(projectId).addValue("j", job.id().toString()),
            Long.class
        );
        long used = counted == null ? 0 : counted;
        Modules mods = modules.load(projectId);
        List<Outcome> outcomes = new ArrayList<>();
        Totals totals = Totals.ZERO;
        for (int i = 0; i < drafts.size(); i++) {
            Draft d = drafts.get(i);
            Evaluated e = evaluate(
                projectId,
                job.id(),
                d,
                mods,
                policy,
                used >= maxCases
            );
            if (
                "ACCEPTED".equals(e.status) || "PROPOSED".equals(e.status)
            ) used++;
            UUID resultId = recordResult(projectId, job.id(), d, e);
            outcomes.add(
                new Outcome(
                    i,
                    e.status,
                    e.reason,
                    resultId,
                    e.caseId,
                    e.caseKey,
                    e.similar
                )
            );
            totals = totals.plus(e.totals());
        }
        Totals sum = totals;
        String current = jdbc.queryForObject(
            "SELECT CAST(summary AS CHAR) FROM generation_jobs WHERE project_id = :p AND id = :j",
            GenerationService.p(projectId).addValue("j", job.id().toString()),
            String.class
        );
        if (current != null) sum = sum.plus(
            generation.read(current, Totals.class)
        );
        jdbc.update(
            "UPDATE generation_jobs SET summary = CAST(:s AS JSON), updated_at = :now WHERE project_id = :p AND id = :j",
            GenerationService.p(projectId)
                .addValue("s", generation.write(sum))
                .addValue("j", job.id().toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
        events.append(
            EventDraft.of(
                "generation.drafts_processed",
                projectId,
                EventStage.TEST_DESIGN,
                totals.invalid() > 0 ? EventSeverity.WARN : EventSeverity.INFO,
                drafts.size() +
                    " drafts: " +
                    totals.created() +
                    " created, " +
                    totals.updated() +
                    " updated, " +
                    totals.unchanged() +
                    " unchanged, " +
                    totals.duplicate() +
                    " duplicates, " +
                    totals.proposed() +
                    " held for approval, " +
                    totals.invalid() +
                    " invalid"
            )
                .withJob(job.id())
                .withMetadata(json.convertValue(totals, Map.class)),
            job.correlationId()
        );
        return new BatchResult(outcomes, totals);
    }

    private static final class Evaluated {

        String status;
        String reason;
        UUID moduleId;
        Content content;
        String fingerprint;
        UUID caseId;
        String caseKey;
        UUID similar;
        String errors;
        boolean updated;

        Totals totals() {
            return switch (status) {
                case "ACCEPTED" -> updated
                    ? new Totals(0, 1, 0, 0, 0, 0)
                    : new Totals(1, 0, 0, 0, 0, 0);
                case "UNCHANGED" -> new Totals(0, 0, 1, 0, 0, 0);
                case "DUPLICATE" -> new Totals(0, 0, 0, 1, 0, 0);
                case "PROPOSED" -> new Totals(0, 0, 0, 0, 1, 0);
                default -> new Totals(0, 0, 0, 0, 0, 1);
            };
        }
    }

    private Evaluated evaluate(
        UUID projectId,
        UUID jobId,
        Draft d,
        Modules mods,
        Policy policy,
        boolean limitReached
    ) {
        Evaluated e = new Evaluated();
        if (d == null || d.content() == null) {
            e.status = "INVALID";
            e.reason = "SCHEMA";
            e.errors = "content is required";
            return e;
        }
        Content c = TestCaseRules.normalize(d.content(), "UNKNOWN");
        List<String> errors = TestCaseRules.validate(c);
        if (!errors.isEmpty()) {
            e.status = "INVALID";
            e.reason = "SCHEMA";
            e.content = c;
            e.errors = String.join(
                "; ",
                errors.subList(0, Math.min(10, errors.size()))
            );
            return e;
        }
        DraftEvidence.Checked checked = DraftEvidence.check(
            c,
            known(projectId, c.evidenceRefs())
        );
        c = TestCaseRules.normalize(checked.content(), "UNKNOWN");
        UUID moduleId =
            d.moduleId() != null &&
            mods.paths().containsKey(d.moduleId()) &&
            modules.exists(projectId, d.moduleId())
                ? d.moduleId()
                : moduleOfRefs(projectId, c.evidenceRefs());
        e.moduleId = moduleId;
        e.content = c;
        e.fingerprint = TestCaseRules.fingerprint(c);
        if (limitReached) {
            e.status = "INVALID";
            e.reason = "LIMIT";
            e.errors = "The run reached its maximum number of cases";
            return e;
        }
        // The same scenario was already proposed in this run (e.g. by another design agent).
        List<String> held = jdbc.queryForList(
            "SELECT id FROM generation_results WHERE project_id = :p AND generation_job_id = :j AND status = 'PROPOSED' " +
                "AND fingerprint = :f AND " +
                (moduleId == null ? "module_id IS NULL" : "module_id = :m") +
                " LIMIT 1",
            GenerationService.p(projectId)
                .addValue("j", jobId.toString())
                .addValue("f", e.fingerprint)
                .addValue("m", moduleId == null ? null : moduleId.toString()),
            String.class
        );
        if (!held.isEmpty()) {
            e.status = "DUPLICATE";
            e.reason = "SAME_RUN";
            return e;
        }
        Existing existing = store
            .findScenario(projectId, moduleId, e.fingerprint)
            .orElse(null);
        Write write = new Write(
            moduleId,
            c,
            "GENERATED",
            TestCaseStore.GENERATOR,
            "Generated from evidence",
            jobId
        );
        if (existing != null) {
            e.caseId = existing.id();
            e.caseKey = existing.key();
            if (
                jobId.toString().equals(lastJob(projectId, existing.id())) &&
                !TestCaseRules.contentHash(c, moduleId).equals(
                    existing.contentSha256()
                )
            ) {
                e.status = "DUPLICATE";
                e.reason = "SAME_RUN";
            } else if (
                TestCaseRules.contentHash(c, moduleId).equals(
                    existing.contentSha256()
                )
            ) {
                e.status = jobId
                    .toString()
                    .equals(lastJob(projectId, existing.id()))
                    ? "DUPLICATE"
                    : "UNCHANGED";
                e.reason = "DUPLICATE".equals(e.status)
                    ? "SAME_RUN"
                    : "UNCHANGED";
            } else if (
                "DEPRECATED".equals(existing.status()) ||
                "ARCHIVED".equals(existing.status())
            ) {
                e.status = "UNCHANGED";
                e.reason = "RETIRED";
            } else if (
                "GENERATED".equals(existing.source()) &&
                TestCaseStore.GENERATOR.equals(existing.lastCreatedBy()) &&
                !TestCaseRules.reviewed(existing.status()) &&
                !"BLOCKED".equals(existing.status())
            ) {
                Written w = store.update(projectId, existing, write);
                e.status = "ACCEPTED";
                e.reason = "UPDATED";
                e.updated = true;
                e.caseKey = w.key();
            } else {
                e.status = "PROPOSED";
                e.reason = "REVIEWED_CASE_UPDATE";
            }
            return e;
        }
        List<SimilarCase> similar = store.similar(
            projectId,
            moduleId,
            c,
            null,
            NEAR_DUPLICATE
        );
        String hold = null;
        if (!similar.isEmpty()) {
            hold = "NEAR_DUPLICATE";
            e.similar = similar.get(0).id();
        } else if (!policy.autoAccept()) hold = "APPROVAL_REQUIRED";
        else if (
            policy.approveHighRisk() &&
            Set.of("HIGH", "DESTRUCTIVE").contains(c.mutationRisk())
        ) hold = "HIGH_RISK";
        else if (
            policy.approveLowConfidence() && "LOW".equals(c.confidence())
        ) hold = "LOW_CONFIDENCE";
        else if (
            policy.approveUnverified() &&
            Set.of("INFERRED", "UNKNOWN").contains(TestCaseRules.basis(c))
        ) hold = "UNVERIFIED";
        if (hold != null) {
            e.status = "PROPOSED";
            e.reason = hold;
            return e;
        }
        Written w = store.insert(projectId, write);
        store.flagSimilar(
            projectId,
            w.id(),
            store.similar(projectId, moduleId, c, w.id(), TestCaseRules.SIMILAR)
        );
        e.status = "ACCEPTED";
        e.reason = "CREATED";
        e.caseId = w.id();
        e.caseKey = w.key();
        return e;
    }

    private String lastJob(UUID projectId, UUID caseId) {
        List<String> found = jdbc.queryForList(
            "SELECT last_generation_job_id FROM test_cases WHERE project_id = :p AND id = :id",
            GenerationService.p(projectId).addValue("id", caseId.toString()),
            String.class
        );
        return found.isEmpty() ? null : found.get(0);
    }

    private UUID recordResult(
        UUID projectId,
        UUID jobId,
        Draft d,
        Evaluated e
    ) {
        UUID id = Ids.newId();
        Content content =
            e.content != null ? e.content : d == null ? null : d.content();
        jdbc.update(
            "INSERT INTO generation_results (id, project_id, generation_job_id, item_type, status, reason_code, fingerprint, " +
                "module_id, target_resource_id, similar_case_id, agent, content, rejection_reason, created_at) VALUES (:id, :p, " +
                ":j, 'TEST_CASE', :s, :reason, :fp, :m, :target, :similar, :agent, CAST(:content AS JSON), :errors, :now)",
            GenerationService.p(projectId)
                .addValue("id", id.toString())
                .addValue("j", jobId.toString())
                .addValue("s", e.status)
                .addValue("reason", e.reason)
                .addValue("fp", e.fingerprint)
                .addValue(
                    "m",
                    e.moduleId == null ? null : e.moduleId.toString()
                )
                .addValue(
                    "target",
                    e.caseId == null ? null : e.caseId.toString()
                )
                .addValue(
                    "similar",
                    e.similar == null ? null : e.similar.toString()
                )
                .addValue(
                    "agent",
                    d == null || d.agent() == null
                        ? null
                        : d
                              .agent()
                              .substring(0, Math.min(64, d.agent().length()))
                )
                .addValue(
                    "content",
                    generation.write(content == null ? Map.of() : content)
                )
                .addValue("errors", e.errors)
                .addValue("now", Timestamp.from(clock.instant()))
        );
        return id;
    }

    /** Which of the referenced records exist in this project, and which requirements are approved. */
    private DraftEvidence.Known known(UUID projectId, List<Ref> refs) {
        Map<String, List<String>> byKind = new HashMap<>();
        for (Ref r : refs)
            byKind
                .computeIfAbsent(r.kind(), k -> new ArrayList<>())
                .add(r.id().toString());
        Set<String> found = new HashSet<>();
        Set<UUID> approved = new HashSet<>();
        Map<String, String> tables = Map.of(
            "MODULE",
            "application_modules",
            "PAGE",
            "application_pages",
            "UI_ELEMENT",
            "ui_elements",
            "API_ENDPOINT",
            "api_endpoints",
            "EVIDENCE",
            "exploration_evidence",
            "REQUIREMENT",
            "requirements",
            "TEST_CASE",
            "test_cases"
        );
        byKind.forEach((kind, ids) -> {
            String table = tables.get(kind);
            if (table == null) return;
            String extra = "REQUIREMENT".equals(kind) ? ", status" : ", NULL";
            jdbc.query(
                "SELECT id" +
                    extra +
                    " FROM " +
                    table +
                    " WHERE project_id = :p AND id IN (:ids)",
                GenerationService.p(projectId).addValue("ids", ids),
                rs -> {
                    found.add(kind + ":" + rs.getString(1));
                    if ("APPROVED".equals(rs.getString(2))) approved.add(
                        UUID.fromString(rs.getString(1))
                    );
                }
            );
        });
        return new DraftEvidence.Known(found, approved);
    }

    /** The module of the first referenced page (or element's page), when the draft named none. */
    private UUID moduleOfRefs(UUID projectId, List<Ref> refs) {
        for (Ref r : refs) {
            String sql = switch (r.kind()) {
                case "MODULE" -> "SELECT id FROM application_modules WHERE project_id = :p AND id = :id AND merged_into_id IS NULL";
                case "PAGE" -> "SELECT module_id FROM application_pages WHERE project_id = :p AND id = :id";
                case "UI_ELEMENT" -> "SELECT pg.module_id FROM ui_elements e JOIN application_pages pg ON pg.id = e.page_id " +
                    "WHERE e.project_id = :p AND e.id = :id";
                case "REQUIREMENT" -> "SELECT module_id FROM requirements WHERE project_id = :p AND id = :id";
                default -> null;
            };
            if (sql == null) continue;
            List<String> m = jdbc.queryForList(
                sql,
                GenerationService.p(projectId).addValue(
                    "id",
                    r.id().toString()
                ),
                String.class
            );
            if (!m.isEmpty() && m.get(0) != null) return UUID.fromString(
                m.get(0)
            );
        }
        return null;
    }

    private Object read(String raw) {
        try {
            return json.readValue(raw, Object.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored knowledge graph data is unreadable",
                e
            );
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(String raw) {
        Object v = read(raw);
        return v instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** Text of a JSON array of strings or of objects with the given field. */
    private List<String> strings(String raw, String field) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        if (read(raw) instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof String s) out.add(s);
                else if (
                    o instanceof Map<?, ?> m && m.get(field) != null
                ) out.add(String.valueOf(m.get(field)));
            }
        }
        return out;
    }
}
