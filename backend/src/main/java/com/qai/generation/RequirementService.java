package com.qai.generation;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.qai.generation.RequirementParsers.Parsed;
import com.qai.generation.RequirementParsers.Result;
import com.qai.testcases.ModuleDirectory;
import com.qai.testcases.ModuleDirectory.Modules;
import com.qai.testcases.TestCaseRules;
import com.qai.testcases.TestCaseStore;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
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
 * Generation inputs: uploaded user stories, acceptance criteria, requirements, business rules, CSV lists and
 * OpenAPI documents. Uploads are idempotent (same content, same source) and items are de-duplicated by content, so
 * re-uploading never duplicates requirements. Business rules start PROPOSED and are used for generation only after a
 * project administrator approves them; other items are documented requirements (APPROVED) from the uploader.
 */
@Service
public class RequirementService {

    static final int MAX_CHARS = 1_000_000;
    static final Set<String> SOURCE_KINDS = Set.of(
        "USER_STORIES",
        "ACCEPTANCE_CRITERIA",
        "REQUIREMENTS",
        "BUSINESS_RULES",
        "OPENAPI",
        "CSV"
    );

    /** contract: RequirementSourceInput */
    public record SourceInput(
        String kind,
        String name,
        String content,
        UUID moduleId
    ) {}

    /** contract: RequirementSource */
    public record SourceView(
        UUID id,
        String kind,
        String name,
        String mediaType,
        int sizeBytes,
        String contentSha256,
        int itemCount,
        Instant createdAt
    ) {}

    /** contract: RequirementUploadResult */
    public record UploadResult(
        SourceView source,
        int created,
        int existing,
        List<String> warnings
    ) {}

    /** contract: Requirement */
    public record RequirementView(
        UUID id,
        String key,
        String kind,
        String title,
        String body,
        String status,
        UUID sourceId,
        UUID parentId,
        UUID moduleId,
        String externalRef,
        long testCaseCount,
        Instant createdAt
    ) {}

    public record Decision(String status, UUID moduleId) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final TestCaseStore store;
    private final ModuleDirectory modules;
    private final ProjectEventLog events;
    private final AuditService audit;
    private final ObjectMapper json;
    private final Clock clock;

    public RequirementService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        TestCaseStore store,
        ModuleDirectory modules,
        ProjectEventLog events,
        AuditService audit,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.store = store;
        this.modules = modules;
        this.events = events;
        this.audit = audit;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public UploadResult upload(UUID projectId, SourceInput in) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.GENERATION_RUN
        );
        if (in.kind() == null || !SOURCE_KINDS.contains(in.kind())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "kind must be one of " + SOURCE_KINDS
            );
        }
        String name = in.name() == null ? null : in.name().strip();
        if (name == null || name.isEmpty() || name.length() > 200) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "name: 1 to 200 characters"
            );
        }
        String content = in.content() == null ? "" : in.content();
        if (content.isBlank()) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "content is empty"
        );
        if (content.length() > MAX_CHARS) throw new QaiException(
            ErrorCode.PAYLOAD_TOO_LARGE,
            "content: at most 1,000,000 characters"
        );
        if (
            in.moduleId() != null && !modules.exists(projectId, in.moduleId())
        ) throw QaiException.notFound("Module", in.moduleId());
        String sha = TestCaseRules.sha256(content);
        store.lock(projectId);
        List<SourceView> same = jdbc.query(
            SOURCE +
                "WHERE project_id = :p AND kind = :k AND content_sha256 = :sha",
            p(projectId).addValue("k", in.kind()).addValue("sha", sha),
            this::source
        );
        if (!same.isEmpty()) {
            return new UploadResult(
                same.get(0),
                0,
                same.get(0).itemCount(),
                List.of("This document was already uploaded; nothing changed")
            );
        }
        Result parsed;
        try {
            parsed = RequirementParsers.parse(in.kind(), content, json);
        } catch (IllegalArgumentException e) {
            throw new QaiException(ErrorCode.VALIDATION_FAILED, e.getMessage());
        }
        UUID sourceId = Ids.newId();
        Instant now = clock.instant();
        String mediaType = switch (in.kind()) {
            case "OPENAPI" -> content.stripLeading().startsWith("{")
                ? "application/json"
                : "application/yaml";
            case "CSV" -> "text/csv";
            default -> "text/markdown";
        };
        jdbc.update(
            "INSERT INTO requirement_sources (id, project_id, kind, name, media_type, size_bytes, content_sha256, content, " +
                "item_count, created_by, created_at) VALUES (:id, :p, :k, :name, :mt, :size, :sha, :content, :n, :by, :now)",
            p(projectId)
                .addValue("id", sourceId.toString())
                .addValue("k", in.kind())
                .addValue("name", name)
                .addValue("mt", mediaType)
                .addValue(
                    "size",
                    content.getBytes(StandardCharsets.UTF_8).length
                )
                .addValue("sha", sha)
                .addValue("content", content)
                .addValue("n", parsed.items().size())
                .addValue("by", user.userId().toString())
                .addValue("now", Timestamp.from(now))
        );
        Modules mods = modules.load(projectId);
        List<String> warnings = new ArrayList<>(parsed.warnings());
        List<UUID> ids = new ArrayList<>();
        int created = 0;
        int existing = 0;
        long next = nextNumber(projectId);
        for (Parsed item : parsed.items()) {
            String fp = TestCaseRules.sha256(
                item.kind() + "|" + norm(item.title()) + "|" + norm(item.body())
            );
            List<String> found = jdbc.queryForList(
                "SELECT id FROM requirements WHERE project_id = :p AND fingerprint = :fp",
                p(projectId).addValue("fp", fp),
                String.class
            );
            if (!found.isEmpty()) {
                ids.add(UUID.fromString(found.get(0)));
                existing++;
                continue;
            }
            UUID module = in.moduleId();
            if (item.module() != null) {
                module = mods.resolve(item.module()).orElse(module);
                if (mods.resolve(item.module()).isEmpty()) warnings.add(
                    "Unknown module '" +
                        RequirementParsers.clip(item.module(), 80) +
                        "' ignored"
                );
            }
            UUID id = Ids.newId();
            UUID parent = item.parent() == null ? null : ids.get(item.parent());
            jdbc.update(
                "INSERT INTO requirements (id, project_id, source_id, req_key, kind, title, body, parent_id, module_id, " +
                    "external_ref, status, fingerprint, created_at, updated_at) VALUES (:id, :p, :src, :key, :kind, :title, " +
                    ":body, :parent, :module, :ref, :status, :fp, :now, :now)",
                p(projectId)
                    .addValue("id", id.toString())
                    .addValue("src", sourceId.toString())
                    .addValue("key", "REQ-" + next++)
                    .addValue("kind", item.kind())
                    .addValue("title", item.title())
                    .addValue("body", item.body())
                    .addValue(
                        "parent",
                        parent == null ? null : parent.toString()
                    )
                    .addValue(
                        "module",
                        module == null ? null : module.toString()
                    )
                    .addValue("ref", item.externalRef())
                    .addValue(
                        "status",
                        "BUSINESS_RULE".equals(item.kind())
                            ? "PROPOSED"
                            : "APPROVED"
                    )
                    .addValue("fp", fp)
                    .addValue("now", Timestamp.from(now))
            );
            ids.add(id);
            created++;
        }
        audit.record(
            Actor.user(user.userId()),
            "requirement.upload",
            "requirement_source",
            sourceId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("kind", in.kind(), "created", created, "existing", existing)
        );
        events.append(
            EventDraft.of(
                "requirement.source_added",
                projectId,
                EventStage.TEST_DESIGN,
                EventSeverity.INFO,
                "Requirements uploaded (" +
                    in.kind() +
                    "): " +
                    created +
                    " new, " +
                    existing +
                    " already known"
            ).withMetadata(
                Map.of(
                    "sourceId",
                    sourceId.toString(),
                    "created",
                    created,
                    "existing",
                    existing
                )
            )
        );
        SourceView view = jdbc
            .query(
                SOURCE + "WHERE project_id = :p AND id = :id",
                p(projectId).addValue("id", sourceId.toString()),
                this::source
            )
            .get(0);
        return new UploadResult(
            view,
            created,
            existing,
            warnings.size() > 50 ? warnings.subList(0, 50) : warnings
        );
    }

    @Transactional(readOnly = true)
    public List<SourceView> sources(UUID projectId) {
        access.require(projectId, Permission.GENERATION_READ);
        return jdbc.query(
            SOURCE + "WHERE project_id = :p ORDER BY created_at DESC LIMIT 200",
            p(projectId),
            this::source
        );
    }

    @Transactional(readOnly = true)
    public PageResponse<RequirementView> list(
        UUID projectId,
        String kind,
        String status,
        UUID sourceId,
        String q,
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
        if (kind != null) {
            where.append(" AND r.kind = :kind");
            p.addValue("kind", kind);
        }
        if (status != null) {
            where.append(" AND r.status = :status");
            p.addValue("status", status);
        }
        if (sourceId != null) {
            where.append(" AND r.source_id = :src");
            p.addValue("src", sourceId.toString());
        }
        if (q != null && !q.isBlank()) {
            where.append(" AND (r.title LIKE :q OR r.req_key LIKE :q)");
            p.addValue(
                "q",
                "%" +
                    q
                        .strip()
                        .replace("\\", "\\\\")
                        .replace("%", "\\%")
                        .replace("_", "\\_") +
                    "%"
            );
        }
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM requirements r" + where,
            p,
            Long.class
        );
        p.addValue("limit", s).addValue("offset", (long) pg * s);
        List<RequirementView> items = jdbc.query(
            REQUIREMENT +
                where +
                " ORDER BY CAST(SUBSTRING(r.req_key, 5) AS UNSIGNED) LIMIT :limit OFFSET :offset",
            p,
            this::requirement
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    /** Approve, reject or retire a requirement and/or assign its module. Approving business rules needs project.update. */
    @Transactional
    public RequirementView decide(UUID projectId, UUID id, Decision d) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.GENERATION_RUN
        );
        RequirementView r = get(projectId, id);
        if (d.status() != null) {
            if (
                !Set.of("APPROVED", "REJECTED", "RETIRED", "PROPOSED").contains(
                    d.status()
                )
            ) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "status must be APPROVED, REJECTED, RETIRED or PROPOSED"
                );
            }
            if (
                "BUSINESS_RULE".equals(r.kind()) &&
                "APPROVED".equals(d.status())
            ) {
                access.require(projectId, Permission.PROJECT_UPDATE);
            }
        }
        if (
            d.moduleId() != null && !modules.exists(projectId, d.moduleId())
        ) throw QaiException.notFound("Module", d.moduleId());
        jdbc.update(
            "UPDATE requirements SET status = COALESCE(:status, status), module_id = COALESCE(:module, module_id), " +
                "decided_by = CASE WHEN :status IS NULL THEN decided_by ELSE :by END, " +
                "decided_at = CASE WHEN :status IS NULL THEN decided_at ELSE :now END, updated_at = :now " +
                "WHERE project_id = :p AND id = :id",
            p(projectId)
                .addValue("id", id.toString())
                .addValue("status", d.status())
                .addValue(
                    "module",
                    d.moduleId() == null ? null : d.moduleId().toString()
                )
                .addValue("by", user.userId().toString())
                .addValue("now", Timestamp.from(clock.instant()))
        );
        if (d.status() != null && !d.status().equals(r.status())) {
            audit.record(
                Actor.user(user.userId()),
                "requirement.decide",
                "requirement",
                id.toString(),
                projectId,
                Outcome.SUCCESS,
                Map.of("from", r.status(), "to", d.status())
            );
            events.append(
                EventDraft.of(
                    "requirement.status_changed",
                    projectId,
                    EventStage.TEST_DESIGN,
                    EventSeverity.INFO,
                    r.key() +
                        " (" +
                        r.kind().toLowerCase(Locale.ROOT).replace('_', ' ') +
                        "): " +
                        r.status() +
                        " → " +
                        d.status()
                ).withMetadata(Map.of("requirementId", id.toString()))
            );
        }
        return get(projectId, id);
    }

    private RequirementView get(UUID projectId, UUID id) {
        List<RequirementView> found = jdbc.query(
            REQUIREMENT + " WHERE r.project_id = :p AND r.id = :id",
            p(projectId).addValue("id", id.toString()),
            this::requirement
        );
        if (found.isEmpty()) throw QaiException.notFound("Requirement", id);
        return found.get(0);
    }

    private long nextNumber(UUID projectId) {
        Long max = jdbc.queryForObject(
            "SELECT COALESCE(MAX(CAST(SUBSTRING(req_key, 5) AS UNSIGNED)), 0) FROM requirements WHERE project_id = :p",
            p(projectId),
            Long.class
        );
        return (max == null ? 0 : max) + 1;
    }

    private static final String SOURCE =
        "SELECT id, kind, name, media_type, size_bytes, content_sha256, item_count, created_at FROM requirement_sources ";

    private static final String REQUIREMENT =
        "SELECT r.id, r.req_key, r.kind, r.title, r.body, r.status, r.source_id, r.parent_id, r.module_id, r.external_ref, " +
        "r.created_at, (SELECT COUNT(*) FROM test_case_links l WHERE l.project_id = r.project_id AND l.target_kind = 'REQUIREMENT' " +
        "AND l.target_id = r.id) cases FROM requirements r";

    private SourceView source(ResultSet rs, int i) throws SQLException {
        return new SourceView(
            UUID.fromString(rs.getString("id")),
            rs.getString("kind"),
            rs.getString("name"),
            rs.getString("media_type"),
            rs.getInt("size_bytes"),
            rs.getString("content_sha256"),
            rs.getInt("item_count"),
            rs.getTimestamp("created_at").toInstant()
        );
    }

    private RequirementView requirement(
        ResultSet rs,
        int i
    ) throws SQLException {
        return new RequirementView(
            UUID.fromString(rs.getString("id")),
            rs.getString("req_key"),
            rs.getString("kind"),
            rs.getString("title"),
            rs.getString("body"),
            rs.getString("status"),
            UUID.fromString(rs.getString("source_id")),
            uuid(rs.getString("parent_id")),
            uuid(rs.getString("module_id")),
            rs.getString("external_ref"),
            rs.getLong("cases"),
            rs.getTimestamp("created_at").toInstant()
        );
    }

    static UUID uuid(String s) {
        return s == null ? null : UUID.fromString(s);
    }

    static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }

    private static String norm(String s) {
        return s == null
            ? ""
            : s
                  .toLowerCase(Locale.ROOT)
                  .replaceAll("[^\\p{L}\\p{N}]+", " ")
                  .strip();
    }
}
