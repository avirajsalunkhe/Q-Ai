package com.qai.testcases;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.testcases.TestCaseModel.Content;
import com.qai.testcases.TestCaseModel.Ref;
import com.qai.testcases.TestCaseModel.Step;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Persistence of test cases (MySQL is authoritative). Callers authorize and validate; every write runs inside the
 * caller's transaction after {@link #lock}, which serialises writers of one project so scenario identity checks and
 * key allocation are race-free. Content is stored only in normalised, validated form.
 */
@Component
public class TestCaseStore {

    /** Generator, importer or user id recorded as a version's author. */
    public static final String GENERATOR = "generator";

    public record Write(
        UUID moduleId,
        Content content,
        String source,
        String createdBy,
        String changeNote,
        UUID generationJobId
    ) {}

    public record Existing(
        UUID id,
        String key,
        UUID moduleId,
        String status,
        String source,
        int currentVersion,
        String fingerprint,
        String contentSha256,
        String lastCreatedBy
    ) {}

    public enum Kind {
        CREATED,
        UPDATED,
        UNCHANGED,
    }

    public record Written(
        Kind kind,
        UUID id,
        String key,
        int version,
        String status
    ) {}

    public record SimilarCase(
        UUID id,
        String key,
        String title,
        double score
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public TestCaseStore(
        NamedParameterJdbcTemplate jdbc,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /** Serialises test case writers of one project until the transaction ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(UUID projectId) {
        List<String> found = jdbc.queryForList(
            "SELECT id FROM projects WHERE id = :p FOR UPDATE",
            new MapSqlParameterSource("p", projectId.toString()),
            String.class
        );
        if (found.isEmpty()) throw QaiException.notFound("Project", projectId);
    }

    // --- reads -----------------------------------------------------------------------------------------------------

    private static final String EXISTING =
        "SELECT c.id, c.case_key, c.module_id, c.status, c.source, c.current_version, c.fingerprint, " +
        "c.content_sha256, v.created_by FROM test_cases c LEFT JOIN test_case_versions v ON v.test_case_id = c.id " +
        "AND v.version_number = c.current_version WHERE c.project_id = :p ";

    public Optional<Existing> find(UUID projectId, UUID id) {
        return jdbc
            .query(
                EXISTING + "AND c.id = :id",
                params(projectId).addValue("id", id.toString()),
                this::existing
            )
            .stream()
            .findFirst();
    }

    public Optional<Existing> findByKey(UUID projectId, String key) {
        return jdbc
            .query(
                EXISTING + "AND c.case_key = :k",
                params(projectId).addValue("k", key),
                this::existing
            )
            .stream()
            .findFirst();
    }

    /** The oldest case of this scenario in the module (moduleId null = unassigned). */
    public Optional<Existing> findScenario(
        UUID projectId,
        UUID moduleId,
        String fingerprint
    ) {
        MapSqlParameterSource p = params(projectId).addValue("f", fingerprint);
        String module;
        if (moduleId == null) module = "AND c.module_id IS NULL ";
        else {
            module = "AND c.module_id = :m ";
            p.addValue("m", moduleId.toString());
        }
        return jdbc
            .query(
                EXISTING +
                    "AND c.fingerprint = :f " +
                    module +
                    "ORDER BY c.created_at, c.id LIMIT 1",
                p,
                this::existing
            )
            .stream()
            .findFirst();
    }

    private Existing existing(ResultSet rs, int i) throws SQLException {
        return new Existing(
            UUID.fromString(rs.getString(1)),
            rs.getString(2),
            uuid(rs.getString(3)),
            rs.getString(4),
            rs.getString(5),
            rs.getInt(6),
            rs.getString(7),
            rs.getString(8),
            rs.getString(9)
        );
    }

    /** Content of a version (the current one when version is null). Legacy rows without content are rebuilt. */
    public Optional<Content> content(UUID projectId, UUID id, Integer version) {
        MapSqlParameterSource p = params(projectId).addValue(
            "id",
            id.toString()
        );
        String sql =
            "SELECT CAST(v.content AS CHAR) content, v.title, v.description, v.preconditions, v.priority, " +
            "CAST(v.steps AS CHAR) steps, CAST(v.tags AS CHAR) tags, c.category FROM test_case_versions v " +
            "JOIN test_cases c ON c.id = v.test_case_id WHERE v.project_id = :p AND v.test_case_id = :id AND ";
        if (version == null) sql += "v.version_number = c.current_version";
        else {
            sql += "v.version_number = :n";
            p.addValue("n", version);
        }
        return jdbc
            .query(sql, p, (rs, i) -> contentOf(rs))
            .stream()
            .findFirst();
    }

    Content contentOf(ResultSet rs) throws SQLException {
        try {
            String content = rs.getString("content");
            if (content != null) return json.readValue(content, Content.class);
            List<Step> steps = new ArrayList<>();
            String legacy = rs.getString("steps");
            if (legacy != null) {
                for (Map<?, ?> s : json.readValue(legacy, Map[].class)) {
                    Object expected = s.get("expected");
                    steps.add(
                        new Step(
                            null,
                            String.valueOf(s.get("action")),
                            expected == null ? null : expected.toString(),
                            null
                        )
                    );
                }
            }
            String tags = rs.getString("tags");
            String pre = rs.getString("preconditions");
            return TestCaseRules.normalize(
                new Content(
                    rs.getString("title"),
                    rs.getString("description"),
                    null,
                    rs.getString("category") == null
                        ? "FUNCTIONAL"
                        : rs.getString("category"),
                    "POSITIVE",
                    rs.getString("priority"),
                    "MAJOR",
                    tags == null
                        ? List.of()
                        : List.of(json.readValue(tags, String[].class)),
                    pre == null ? List.of() : List.of(pre.split("\n")),
                    List.of(),
                    steps,
                    List.of(),
                    List.of(),
                    null,
                    List.of(),
                    "NONE",
                    "AUTOMATABLE",
                    "MEDIUM",
                    List.of(),
                    List.of()
                ),
                "DOCUMENTED"
            );
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored test case content is unreadable",
                e
            );
        }
    }

    public long scriptCount(UUID projectId, UUID id) {
        Long n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM test_script_cases WHERE project_id = :p AND test_case_id = :id",
            params(projectId).addValue("id", id.toString()),
            Long.class
        );
        return n == null ? 0 : n;
    }

    // --- writes ----------------------------------------------------------------------------------------------------

    /** A new case (version 1, status DRAFT). Content must be normalised and valid. */
    public Written insert(UUID projectId, Write w) {
        UUID id = Ids.newId();
        String key = nextKey(projectId);
        Instant now = clock.instant();
        Content c = w.content();
        jdbc.update(
            "INSERT INTO test_cases (id, project_id, module_id, case_key, title, priority, category, subcategory, severity, " +
                "basis, mutation_risk, automation_feasibility, confidence, required_role, fingerprint, content_sha256, status, " +
                "source, last_generation_job_id, current_version, created_at, updated_at) VALUES (:id, :p, :m, :key, :title, " +
                ":priority, :category, :sub, :severity, :basis, :risk, :feasibility, :confidence, :role, :fp, :hash, 'DRAFT', " +
                ":source, :gen, 1, :now, :now)",
            columns(projectId, w)
                .addValue("id", id.toString())
                .addValue("key", key)
                .addValue("now", Timestamp.from(now))
        );
        version(projectId, id, 1, w, now);
        links(projectId, id, w.moduleId(), c.evidenceRefs(), now);
        return new Written(Kind.CREATED, id, key, 1, "DRAFT");
    }

    /**
     * A new version of an existing case (id and key never change). UNCHANGED when module and content are equal.
     * A reviewed case whose content changes returns to DRAFT, because its validation no longer applies.
     */
    public Written update(UUID projectId, Existing e, Write w) {
        return update(projectId, e, w, false);
    }

    /**
     * @param keepStatus keep the lifecycle status (maintenance versions that only re-point evidence); otherwise a
     *     reviewed case goes back to DRAFT for re-validation
     */
    public Written update(UUID projectId, Existing e, Write w, boolean keepStatus) {
        String hash = TestCaseRules.contentHash(w.content(), w.moduleId());
        if (hash.equals(e.contentSha256())) {
            return new Written(
                Kind.UNCHANGED,
                e.id(),
                e.key(),
                e.currentVersion(),
                e.status()
            );
        }
        int version = e.currentVersion() + 1;
        Instant now = clock.instant();
        String status = !keepStatus && TestCaseRules.reviewed(e.status())
            ? "DRAFT"
            : e.status();
        int n = jdbc.update(
            "UPDATE test_cases SET module_id = :m, title = :title, priority = :priority, category = :category, " +
                "subcategory = :sub, severity = :severity, basis = :basis, mutation_risk = :risk, " +
                "automation_feasibility = :feasibility, confidence = :confidence, required_role = :role, fingerprint = :fp, " +
                "content_sha256 = :hash, status = :status, last_generation_job_id = COALESCE(:gen, last_generation_job_id), " +
                "current_version = :v, updated_at = :now, version = version + 1 " +
                "WHERE project_id = :p AND id = :id AND current_version = :base",
            columns(projectId, w)
                .addValue("id", e.id().toString())
                .addValue("status", status)
                .addValue("v", version)
                .addValue("base", e.currentVersion())
                .addValue("now", Timestamp.from(now))
        );
        if (n == 0) throw new QaiException(
            ErrorCode.CONFLICT,
            "The test case was changed concurrently; reload it"
        );
        version(projectId, e.id(), version, w, now);
        links(projectId, e.id(), w.moduleId(), w.content().evidenceRefs(), now);
        return new Written(Kind.UPDATED, e.id(), e.key(), version, status);
    }

    public void setStatus(
        UUID projectId,
        UUID id,
        String status,
        String blockedReason
    ) {
        jdbc.update(
            "UPDATE test_cases SET status = :s, blocked_reason = :r, updated_at = :now, version = version + 1 " +
                "WHERE project_id = :p AND id = :id",
            params(projectId)
                .addValue("id", id.toString())
                .addValue("s", status)
                .addValue("r", "BLOCKED".equals(status) ? blockedReason : null)
                .addValue("now", Timestamp.from(clock.instant()))
        );
    }

    private MapSqlParameterSource columns(UUID projectId, Write w) {
        Content c = w.content();
        return params(projectId)
            .addValue(
                "m",
                w.moduleId() == null ? null : w.moduleId().toString()
            )
            .addValue("title", c.title())
            .addValue("priority", c.priority())
            .addValue("category", c.category())
            .addValue("sub", c.subcategory())
            .addValue("severity", c.severity())
            .addValue("basis", TestCaseRules.basis(c))
            .addValue("risk", c.mutationRisk())
            .addValue("feasibility", c.automationFeasibility())
            .addValue("confidence", c.confidence())
            .addValue("role", c.requiredRole())
            .addValue("fp", TestCaseRules.fingerprint(c))
            .addValue("hash", TestCaseRules.contentHash(c, w.moduleId()))
            .addValue("source", w.source())
            .addValue(
                "gen",
                w.generationJobId() == null
                    ? null
                    : w.generationJobId().toString()
            );
    }

    private void version(
        UUID projectId,
        UUID id,
        int number,
        Write w,
        Instant now
    ) {
        Content c = w.content();
        List<Map<String, Object>> legacySteps = new ArrayList<>();
        for (Step s : c.steps()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("order", s.order());
            m.put("action", s.action());
            if (s.expected() != null) m.put("expected", s.expected());
            legacySteps.add(m);
        }
        jdbc.update(
            "INSERT INTO test_case_versions (id, project_id, test_case_id, version_number, title, description, preconditions, " +
                "priority, steps, tags, content, content_sha256, fingerprint, source, change_note, generation_job_id, " +
                "created_by, created_at) VALUES (:vid, :p, :id, :n, :title, :description, :pre, :priority, CAST(:steps AS JSON), " +
                "CAST(:tags AS JSON), CAST(:content AS JSON), :hash, :fp, :source, :note, :gen, :by, :now)",
            params(projectId)
                .addValue("vid", Ids.newId().toString())
                .addValue("id", id.toString())
                .addValue("n", number)
                .addValue("title", c.title())
                .addValue("description", c.description())
                .addValue(
                    "pre",
                    c.preconditions().isEmpty()
                        ? null
                        : String.join("\n", c.preconditions())
                )
                .addValue("priority", c.priority())
                .addValue("steps", write(legacySteps))
                .addValue("tags", write(c.tags()))
                .addValue("content", write(c))
                .addValue("hash", TestCaseRules.contentHash(c, w.moduleId()))
                .addValue("fp", TestCaseRules.fingerprint(c))
                .addValue("source", w.source())
                .addValue(
                    "note",
                    w.changeNote() == null ? null : clip(w.changeNote(), 500)
                )
                .addValue(
                    "gen",
                    w.generationJobId() == null
                        ? null
                        : w.generationJobId().toString()
                )
                .addValue("by", w.createdBy())
                .addValue("now", Timestamp.from(now))
        );
    }

    /** Rebuilds the traceability links of a case from its current references (plus its module). */
    private void links(
        UUID projectId,
        UUID id,
        UUID moduleId,
        List<Ref> refs,
        Instant now
    ) {
        jdbc.update(
            "DELETE FROM test_case_links WHERE project_id = :p AND test_case_id = :id",
            params(projectId).addValue("id", id.toString())
        );
        List<MapSqlParameterSource> rows = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        List<Ref> all = new ArrayList<>(refs);
        if (moduleId != null) all.add(new Ref("MODULE", moduleId, null));
        for (Ref r : all) {
            if (!seen.add(r.kind() + r.id())) continue;
            rows.add(
                params(projectId)
                    .addValue("id", id.toString())
                    .addValue("kind", r.kind())
                    .addValue("target", r.id().toString())
                    .addValue("now", Timestamp.from(now))
            );
        }
        if (!rows.isEmpty()) jdbc.batchUpdate(
            "INSERT INTO test_case_links (project_id, test_case_id, target_kind, target_id, created_at) " +
                "VALUES (:p, :id, :kind, :target, :now)",
            rows.toArray(MapSqlParameterSource[]::new)
        );
    }

    // --- near-duplicates -------------------------------------------------------------------------------------------

    /** Other live cases of the same module whose text similarity reaches {@code threshold}, most similar first. */
    public List<SimilarCase> similar(
        UUID projectId,
        UUID moduleId,
        Content c,
        UUID exclude,
        double threshold
    ) {
        Set<String> mine = TestCaseRules.tokens(c);
        MapSqlParameterSource p = params(projectId);
        String module;
        if (moduleId == null) module = "c.module_id IS NULL";
        else {
            module = "c.module_id = :m";
            p.addValue("m", moduleId.toString());
        }
        List<SimilarCase> out = new ArrayList<>();
        jdbc.query(
            "SELECT c.id, c.case_key, c.title, CAST(v.content AS CHAR) content, v.title, v.description, v.preconditions, " +
                "v.priority, CAST(v.steps AS CHAR) steps, CAST(v.tags AS CHAR) tags, c.category FROM test_cases c " +
                "JOIN test_case_versions v ON v.test_case_id = c.id AND v.version_number = c.current_version " +
                "WHERE c.project_id = :p AND " +
                module +
                " AND c.status NOT IN ('DEPRECATED', 'ARCHIVED') " +
                "ORDER BY c.updated_at DESC LIMIT 2000",
            p,
            rs -> {
                UUID other = UUID.fromString(rs.getString(1));
                if (other.equals(exclude)) return;
                double score = TestCaseRules.similarity(
                    mine,
                    TestCaseRules.tokens(contentOf(rs))
                );
                if (score >= threshold) out.add(
                    new SimilarCase(
                        other,
                        rs.getString(2),
                        rs.getString(3),
                        score
                    )
                );
            }
        );
        out.sort(Comparator.comparingDouble(SimilarCase::score).reversed());
        return out.size() > 20 ? out.subList(0, 20) : out;
    }

    /** Records possible duplicates of a case for review (existing decisions are kept). */
    public void flagSimilar(
        UUID projectId,
        UUID id,
        List<SimilarCase> similar
    ) {
        Timestamp now = Timestamp.from(clock.instant());
        for (SimilarCase s : similar) {
            String a = id.toString();
            String b = s.id().toString();
            String lo = a.compareTo(b) < 0 ? a : b;
            String hi = a.compareTo(b) < 0 ? b : a;
            jdbc.update(
                "INSERT INTO test_case_similarities (project_id, test_case_id, similar_case_id, score, status, created_at, " +
                    "updated_at) VALUES (:p, :a, :b, :s, 'OPEN', :now, :now) ON DUPLICATE KEY UPDATE score = VALUES(score), " +
                    "updated_at = VALUES(updated_at)",
                params(projectId)
                    .addValue("a", lo)
                    .addValue("b", hi)
                    .addValue("s", s.score())
                    .addValue("now", now)
            );
        }
    }

    // --- helpers ---------------------------------------------------------------------------------------------------

    private String nextKey(UUID projectId) {
        Long max = jdbc.queryForObject(
            "SELECT COALESCE(MAX(CAST(SUBSTRING(case_key, 4) AS UNSIGNED)), 0) FROM test_cases " +
                "WHERE project_id = :p AND case_key LIKE 'TC-%'",
            params(projectId),
            Long.class
        );
        return "TC-" + ((max == null ? 0 : max) + 1);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static MapSqlParameterSource params(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }

    static UUID uuid(String s) {
        return s == null ? null : UUID.fromString(s);
    }

    static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }
}
