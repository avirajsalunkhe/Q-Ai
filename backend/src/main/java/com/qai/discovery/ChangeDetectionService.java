package com.qai.discovery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.web.PageResponse;
import com.qai.discovery.ChangeClassifier.Change;
import com.qai.discovery.ChangeClassifier.Item;
import com.qai.discovery.ChangeClassifier.Kind;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Change detection between explorations. The knowledge graph is updated in place, so when an exploration reports
 * its end the observations attributed to it are frozen into a snapshot; once its job has ended the snapshot is
 * compared with the previous one of the same environment and application role ({@link ChangeClassifier}) and the
 * result is stored as a change report with the test cases each change affects.
 */
@Service
public class ChangeDetectionService {

    static final int MAX_ITEMS = 20_000;
    private static final Set<String> TERMINAL = Set.of(
        "SUCCEEDED",
        "PARTIALLY_SUCCEEDED",
        "FAILED",
        "CANCELLED"
    );

    public record ReportSummary(
        UUID id,
        UUID environmentId,
        String appRole,
        UUID explorationId,
        UUID baselineExplorationId,
        String explorationState,
        String state,
        Map<String, Integer> counts,
        String regeneration,
        String regenerationNote,
        UUID scriptRunId,
        List<UUID> affectedModules,
        Instant createdAt,
        Instant processedAt
    ) {}

    public record ChangeItem(
        UUID id,
        String classification,
        String targetKind,
        UUID refId,
        UUID previousRefId,
        UUID moduleId,
        String summary,
        String confidence,
        boolean verified,
        boolean affectsScripts,
        Map<String, Object> before,
        Map<String, Object> after,
        List<UUID> impactedCases
    ) {}

    public record ReportDetail(ReportSummary report, List<ChangeItem> items) {}

    /** An exploration whose snapshot has not been compared yet, with the final state of its job. */
    public record Pending(UUID projectId, UUID snapshotId, String jobState) {}

    /** A newer element that can stand in for a stale one (same page, kind, role, normalized name and rules). */
    public record Replacement(
        UUID elementId,
        String locator,
        UUID pageId,
        String confidence,
        List<String> checks
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final ProjectEventLog events;
    private final ObjectMapper json;
    private final Clock clock;

    public ChangeDetectionService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        ProjectEventLog events,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.events = events;
        this.json = json;
        this.clock = clock;
    }

    // --- snapshots -------------------------------------------------------------------------------------------

    /** Freezes what exploration {@code explorationId} observed (idempotent: a repeated call rebuilds it). */
    @Transactional
    public int snapshot(UUID projectId, UUID explorationId) {
        MapSqlParameterSource p = p(projectId).addValue(
            "x",
            explorationId.toString()
        );
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT x.environment_id, x.created_at, e.base_url, e.api_base_url FROM exploration_jobs x " +
                "JOIN environments e ON e.project_id = x.project_id AND e.id = x.environment_id " +
                "WHERE x.project_id = :p AND x.id = :x",
            p
        );
        if (rows.isEmpty()) return 0;
        Map<String, Object> row = rows.get(0);
        String environmentId = row.get("environment_id").toString();
        Object created = row.get("created_at");
        // DATETIME columns come back as LocalDateTime (session time zone is UTC) or Timestamp depending on the driver.
        Instant started = created instanceof java.time.LocalDateTime ldt
            ? ldt.toInstant(java.time.ZoneOffset.UTC)
            : ((Timestamp) created).toInstant();
        Set<String> appHosts = new LinkedHashSet<>();
        for (Object url : List.of(
            String.valueOf(row.get("base_url")),
            String.valueOf(row.get("api_base_url"))
        ))
            host(url.toString()).ifPresent(appHosts::add);

        List<Item> items = new ArrayList<>();
        Map<String, String> pageKeyById = new HashMap<>();
        Map<String, String> screenshots = new HashMap<>();
        jdbc.query(
            "SELECT page_id, MAX(content_sha256) sha FROM exploration_evidence WHERE project_id = :p AND " +
                "exploration_job_id = :x AND kind = 'SCREENSHOT' AND page_id IS NOT NULL GROUP BY page_id",
            p,
            rs -> {
                screenshots.put(rs.getString(1), rs.getString(2));
            }
        );
        Set<String> modules = new LinkedHashSet<>();
        jdbc.query(
            "SELECT id, route_sha256, route_key, title, CAST(headings AS CHAR) headings, dom_signature, http_status, module_id " +
                "FROM application_pages WHERE project_id = :p AND last_exploration_id = :x",
            p,
            rs -> {
                String pageKey = rs.getString("route_sha256");
                if (pageKey == null) return;
                pageKeyById.put(rs.getString("id"), pageKey);
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("route", rs.getString("route_key"));
                d.put(
                    "title",
                    ChangeClassifier.normalize(rs.getString("title"))
                );
                d.put(
                    "headings",
                    ChangeClassifier.normalize(
                        headings(rs.getString("headings"))
                    )
                );
                d.put("domSignature", rs.getString("dom_signature"));
                int status = rs.getInt("http_status");
                d.put("status", rs.wasNull() ? 200 : status);
                String shot = screenshots.get(rs.getString("id"));
                if (shot != null) d.put("screenshot", shot);
                String module = rs.getString("module_id");
                if (module != null) modules.add(module);
                items.add(
                    new Item(
                        Kind.PAGE,
                        pageKey,
                        rs.getString("id"),
                        module,
                        pageKey,
                        RouteKeys.sha256(
                            d.get("domSignature") +
                                "|" +
                                d.get("title") +
                                "|" +
                                d.get("headings")
                        ),
                        d
                    )
                );
            }
        );
        jdbc.query(
            "SELECT e.id, e.page_id, e.kind, e.role, e.name, e.locator, CAST(e.attributes AS CHAR) attrs, e.revealed_by, " +
                "p.module_id FROM ui_elements e JOIN application_pages p ON p.project_id = e.project_id AND p.id = e.page_id " +
                "WHERE e.project_id = :p AND e.last_exploration_id = :x",
            p,
            rs -> {
                String pageKey = pageKeyById.get(rs.getString("page_id"));
                if (pageKey == null) return;
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("kind", rs.getString("kind"));
                if (rs.getString("role") != null) d.put(
                    "role",
                    rs.getString("role")
                );
                d.put("name", ChangeClassifier.normalize(rs.getString("name")));
                d.put("locator", rs.getString("locator"));
                if (rs.getString("revealed_by") != null) d.put(
                    "revealedBy",
                    rs.getString("revealed_by")
                );
                Map<String, Object> rules = rules(rs.getString("attrs"));
                if (!rules.isEmpty()) d.put("rules", rules);
                String key = RouteKeys.sha256(
                    pageKey +
                        "|" +
                        rs.getString("kind") +
                        "|" +
                        ChangeClassifier.normalize(rs.getString("locator"))
                );
                items.add(
                    new Item(
                        Kind.ELEMENT,
                        key,
                        rs.getString("id"),
                        rs.getString("module_id"),
                        pageKey,
                        RouteKeys.sha256(d.get("name") + "|" + write(rules)),
                        d
                    )
                );
            }
        );
        jdbc.query(
            "SELECT DISTINCT a.id, a.method, a.host, a.route, a.endpoint_sha256, CAST(a.response_shape AS CHAR) shape " +
                "FROM graph_edges g JOIN api_endpoints a ON a.project_id = g.project_id AND a.id = g.to_ref " +
                "WHERE g.project_id = :p AND g.last_exploration_id = :x AND g.relation = 'CALLS'",
            p,
            rs -> {
                String shape = rs.getString("shape");
                String shapeSha =
                    shape == null || shape.isBlank() || "null".equals(shape)
                        ? null
                        : RouteKeys.sha256(canonical(shape));
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("method", rs.getString("method"));
                d.put("host", rs.getString("host"));
                d.put("route", rs.getString("route"));
                if (shapeSha != null) d.put("shape", shapeSha);
                d.put(
                    "external",
                    rs.getString("host") != null &&
                        !appHosts.contains(
                            rs.getString("host").toLowerCase(Locale.ROOT)
                        )
                );
                items.add(
                    new Item(
                        Kind.ENDPOINT,
                        rs.getString("endpoint_sha256"),
                        rs.getString("id"),
                        null,
                        null,
                        shapeSha == null ? RouteKeys.sha256("") : shapeSha,
                        d
                    )
                );
            }
        );
        Set<String> roles = new LinkedHashSet<>();
        jdbc.query(
            "SELECT page_id, app_role, access FROM page_access WHERE project_id = :p AND last_exploration_id = :x",
            p,
            rs -> {
                String pageKey = pageKeyById.get(rs.getString("page_id"));
                if (pageKey == null) return;
                roles.add(rs.getString("app_role"));
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("role", rs.getString("app_role"));
                d.put("access", rs.getString("access"));
                items.add(
                    new Item(
                        Kind.ACCESS,
                        RouteKeys.sha256(
                            pageKey + "|" + rs.getString("app_role")
                        ),
                        rs.getString("page_id"),
                        null,
                        pageKey,
                        RouteKeys.sha256(rs.getString("access")),
                        d
                    )
                );
            }
        );
        Map<String, String> routeByHash = new HashMap<>();
        jdbc.query(
            "SELECT route_sha256, route_key FROM application_pages WHERE project_id = :p AND environment_id = :env AND route_sha256 IS NOT NULL",
            p.addValue("env", environmentId),
            rs -> {
                routeByHash.put(rs.getString(1), rs.getString(2));
            }
        );
        jdbc.query(
            "SELECT from_ref, to_ref FROM graph_edges WHERE project_id = :p AND last_exploration_id = :x AND relation = 'NAVIGATES_TO'",
            p,
            rs -> {
                String pageKey = pageKeyById.get(rs.getString(1));
                if (pageKey == null) return;
                Map<String, Object> d = new LinkedHashMap<>();
                d.put(
                    "target",
                    routeByHash.getOrDefault(rs.getString(2), rs.getString(2))
                );
                items.add(
                    new Item(
                        Kind.NAVIGATION,
                        RouteKeys.sha256(pageKey + "|" + rs.getString(2)),
                        rs.getString(1),
                        null,
                        pageKey,
                        RouteKeys.sha256(rs.getString(2)),
                        d
                    )
                );
            }
        );
        jdbc.query(
            "SELECT id, name, slug, parent_module_id, status, merged_into_id FROM application_modules WHERE project_id = :p AND " +
                "(last_explored_at >= :started OR updated_at >= :started)",
            p.addValue("started", Timestamp.from(started)),
            rs -> {
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("name", rs.getString("name"));
                d.put("slug", rs.getString("slug"));
                if (rs.getString("parent_module_id") != null) d.put(
                    "parentId",
                    rs.getString("parent_module_id")
                );
                d.put("status", rs.getString("status"));
                if (rs.getString("merged_into_id") != null) d.put(
                    "mergedInto",
                    rs.getString("merged_into_id")
                );
                items.add(
                    new Item(
                        Kind.MODULE,
                        RouteKeys.sha256(rs.getString("id")),
                        rs.getString("id"),
                        rs.getString("id"),
                        null,
                        RouteKeys.sha256(
                            d.get("name") +
                                "|" +
                                d.get("parentId") +
                                "|" +
                                d.get("status")
                        ),
                        d
                    )
                );
            }
        );

        boolean truncated = items.size() > MAX_ITEMS;
        List<Item> kept = truncated ? items.subList(0, MAX_ITEMS) : items;
        String role = roles.isEmpty() ? "" : roles.iterator().next();
        Instant now = clock.instant();
        jdbc.update(
            "DELETE FROM graph_snapshots WHERE project_id = :p AND id = :x",
            p
        );
        jdbc.update(
            "INSERT INTO graph_snapshots (id, project_id, environment_id, app_role, started_at, item_count, truncated, created_at) " +
                "VALUES (:x, :p, :env, :role, :started, :n, :t, :now)",
            p
                .addValue("role", role)
                .addValue("n", kept.size())
                .addValue("t", truncated)
                .addValue("now", Timestamp.from(now))
        );
        Map<String, Item> unique = new LinkedHashMap<>();
        for (Item i : kept) unique.putIfAbsent(i.kind() + ":" + i.key(), i);
        List<MapSqlParameterSource> batch = new ArrayList<>();
        for (Item i : unique.values())
            batch.add(
                new MapSqlParameterSource()
                    .addValue("s", explorationId.toString())
                    .addValue("p", projectId.toString())
                    .addValue("kind", i.kind().name())
                    .addValue("key", i.key())
                    .addValue("ref", i.refId())
                    .addValue("module", i.moduleId())
                    .addValue("page", i.pageKey())
                    .addValue("fp", i.fingerprint())
                    .addValue("detail", write(i.detail()))
            );
        if (!batch.isEmpty()) jdbc.batchUpdate(
            "INSERT INTO graph_snapshot_items (snapshot_id, project_id, item_kind, item_key, ref_id, module_id, page_key, " +
                "fingerprint, detail) VALUES (:s, :p, :kind, :key, :ref, :module, :page, :fp, CAST(:detail AS JSON))",
            batch.toArray(new MapSqlParameterSource[0])
        );
        return unique.size();
    }

    /** Snapshots of explorations that have ended and were not compared yet (oldest first). */
    public List<Pending> pending(int limit) {
        return jdbc.query(
            "SELECT s.project_id, s.id, j.state FROM graph_snapshots s JOIN jobs j ON j.id = s.id " +
                "LEFT JOIN change_reports r ON r.project_id = s.project_id AND r.snapshot_id = s.id " +
                "WHERE r.id IS NULL AND j.state IN (:terminal) ORDER BY s.started_at LIMIT :limit",
            new MapSqlParameterSource()
                .addValue("terminal", TERMINAL)
                .addValue("limit", limit),
            (rs, n) ->
                new Pending(
                    UUID.fromString(rs.getString(1)),
                    UUID.fromString(rs.getString(2)),
                    rs.getString(3)
                )
        );
    }

    /** Compares a snapshot with the previous one of its environment and role (idempotent per snapshot). */
    @Transactional
    public UUID detect(UUID projectId, UUID snapshotId, String jobState) {
        MapSqlParameterSource p = p(projectId).addValue(
            "s",
            snapshotId.toString()
        );
        List<String> existing = jdbc.queryForList(
            "SELECT id FROM change_reports WHERE project_id = :p AND snapshot_id = :s",
            p,
            String.class
        );
        if (!existing.isEmpty()) return UUID.fromString(existing.get(0));
        Map<String, Object> snap = jdbc.queryForMap(
            "SELECT environment_id, app_role, started_at FROM graph_snapshots WHERE project_id = :p AND id = :s FOR UPDATE",
            p
        );
        String env = snap.get("environment_id").toString();
        String role = snap.get("app_role").toString();
        List<String> previous = jdbc.queryForList(
            "SELECT s.id FROM graph_snapshots s JOIN jobs j ON j.id = s.id WHERE s.project_id = :p AND s.environment_id = :env " +
                "AND s.app_role = :role AND s.started_at < :started AND s.id <> :s AND j.state IN ('SUCCEEDED', 'PARTIALLY_SUCCEEDED') " +
                "ORDER BY s.started_at DESC LIMIT 1",
            p
                .addValue("env", env)
                .addValue("role", role)
                .addValue("started", snap.get("started_at")),
            String.class
        );
        UUID reportId = Ids.newId();
        Instant now = clock.instant();
        List<Change> changes = previous.isEmpty()
            ? List.of()
            : ChangeClassifier.compare(
                  items(projectId, UUID.fromString(previous.get(0))),
                  items(projectId, snapshotId),
                  "SUCCEEDED".equals(jobState)
              );
        Map<String, List<UUID>> impacted = impacted(projectId, changes);
        Map<String, Integer> counts = new TreeMap<>();
        int real = 0;
        List<MapSqlParameterSource> batch = new ArrayList<>();
        for (Change c : changes) {
            counts.merge(c.classification(), 1, Integer::sum);
            if (!"UNCERTAIN".equals(c.classification())) real++;
            List<UUID> cases = casesFor(impacted, c);
            batch.add(
                p(projectId)
                    .addValue("id", Ids.newId().toString())
                    .addValue("r", reportId.toString())
                    .addValue("cls", c.classification())
                    .addValue("tk", c.targetKind().name())
                    .addValue("key", c.targetKey())
                    .addValue("ref", c.refId())
                    .addValue("prev", c.previousRefId())
                    .addValue("module", c.moduleId())
                    .addValue("summary", c.summary())
                    .addValue("conf", c.confidence())
                    .addValue("verified", c.verified())
                    .addValue("affects", c.affectsScripts())
                    .addValue(
                        "before",
                        c.before() == null ? null : write(c.before())
                    )
                    .addValue(
                        "after",
                        c.after() == null ? null : write(c.after())
                    )
                    .addValue("cases", write(cases))
                    .addValue("now", Timestamp.from(now))
            );
        }
        String state = previous.isEmpty()
            ? "BASELINE"
            : real == 0
              ? "NO_CHANGES"
              : "CHANGES";
        jdbc.update(
            "INSERT INTO change_reports (id, project_id, environment_id, app_role, snapshot_id, baseline_snapshot_id, " +
                "exploration_state, state, counts, regeneration, created_at) VALUES (:id, :p, :env, :role, :s, :base, :js, :state, " +
                "CAST(:counts AS JSON), 'NONE', :now)",
            p
                .addValue("id", reportId.toString())
                .addValue("base", previous.isEmpty() ? null : previous.get(0))
                .addValue("js", jobState)
                .addValue("state", state)
                .addValue("counts", write(counts))
                .addValue("now", Timestamp.from(now))
        );
        if (!batch.isEmpty()) jdbc.batchUpdate(
            "INSERT INTO change_items (id, project_id, report_id, classification, target_kind, target_key, ref_id, previous_ref_id, " +
                "module_id, summary, confidence, verified, affects_scripts, before_state, after_state, impacted_cases, created_at) " +
                "VALUES (:id, :p, :r, :cls, :tk, :key, :ref, :prev, :module, :summary, :conf, :verified, :affects, " +
                "CAST(:before AS JSON), CAST(:after AS JSON), CAST(:cases AS JSON), :now)",
            batch.toArray(new MapSqlParameterSource[0])
        );
        events.append(
            EventDraft.of(
                "maintenance.changes_detected",
                projectId,
                EventStage.EXPLORATION,
                "CHANGES".equals(state)
                    ? EventSeverity.WARN
                    : EventSeverity.INFO,
                switch (state) {
                    case "BASELINE" -> "First exploration of this environment and role: stored as the baseline for change detection";
                    case "NO_CHANGES" -> "Re-exploration found no application changes" +
                        (changes.isEmpty()
                            ? ""
                            : " (" +
                              changes.size() +
                              " observation(s) could not be verified)");
                    default -> "Re-exploration found " +
                        real +
                        " change(s): " +
                        counts;
                }
            ).withMetadata(
                Map.of(
                    "reportId",
                    reportId.toString(),
                    "explorationId",
                    snapshotId.toString(),
                    "state",
                    state
                )
            )
        );
        return reportId;
    }

    /** Records what maintenance decided for a report. */
    public void markProcessed(
        UUID projectId,
        UUID reportId,
        String regeneration,
        String note,
        UUID scriptRunId,
        List<UUID> modules
    ) {
        jdbc.update(
            "UPDATE change_reports SET regeneration = :reg, regeneration_note = :note, script_run_id = :run, " +
                "affected_modules = CAST(:modules AS JSON), processed_at = :now WHERE project_id = :p AND id = :id",
            p(projectId)
                .addValue("id", reportId.toString())
                .addValue("reg", regeneration)
                .addValue(
                    "note",
                    note == null
                        ? null
                        : note.length() > 500
                          ? note.substring(0, 500)
                          : note
                )
                .addValue(
                    "run",
                    scriptRunId == null ? null : scriptRunId.toString()
                )
                .addValue(
                    "modules",
                    write(modules == null ? List.of() : modules)
                )
                .addValue("now", Timestamp.from(clock.instant()))
        );
    }

    /** Reports not yet processed by maintenance (oldest first). */
    public List<ReportDetail> unprocessed(int limit) {
        List<ReportSummary> rows = jdbc.query(
            SUMMARY +
                "WHERE r.processed_at IS NULL ORDER BY r.created_at LIMIT :limit",
            new MapSqlParameterSource().addValue("limit", limit),
            this::summary
        );
        List<ReportDetail> out = new ArrayList<>();
        for (ReportSummary s : rows)
            out.add(new ReportDetail(s, items(s.id())));
        return out;
    }

    // --- reads ------------------------------------------------------------------------------------------------

    @Transactional(readOnly = true)
    public PageResponse<ReportSummary> reports(
        UUID projectId,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.EXPLORATION_READ);
        int s =
            size == null || size < 1
                ? 20
                : Math.min(size, PageResponse.MAX_SIZE);
        int pg = page == null || page < 0 ? 0 : page;
        Long total = jdbc.queryForObject(
            "SELECT COUNT(*) FROM change_reports WHERE project_id = :p",
            p(projectId),
            Long.class
        );
        List<ReportSummary> items = jdbc.query(
            SUMMARY +
                "WHERE r.project_id = :p ORDER BY r.created_at DESC LIMIT :limit OFFSET :offset",
            p(projectId)
                .addValue("limit", s)
                .addValue("offset", pg * s),
            this::summary
        );
        return new PageResponse<>(items, pg, s, total == null ? 0 : total);
    }

    @Transactional(readOnly = true)
    public ReportDetail report(UUID projectId, UUID reportId) {
        access.require(projectId, Permission.EXPLORATION_READ);
        return reportFor(projectId, reportId);
    }

    /** Unchecked read for other modules (callers check access). */
    public ReportDetail reportFor(UUID projectId, UUID reportId) {
        List<ReportSummary> rows = jdbc.query(
            SUMMARY + "WHERE r.project_id = :p AND r.id = :id",
            p(projectId).addValue("id", reportId.toString()),
            this::summary
        );
        if (rows.isEmpty()) throw QaiException.notFound(
            "Change report",
            reportId
        );
        return new ReportDetail(rows.get(0), items(reportId));
    }

    /**
     * A newer element equivalent to a stale one: same page, kind, role, normalized name and validation rules, seen
     * after it, while the stale element was not seen in the page's latest exploration.
     */
    public Optional<Replacement> replacement(UUID projectId, UUID elementId) {
        List<Map<String, Object>> old = jdbc.queryForList(
            "SELECT e.page_id, e.kind, e.role, e.name, CAST(e.attributes AS CHAR) attrs, e.last_seen_at, e.last_exploration_id, " +
                "p.last_exploration_id page_exploration FROM ui_elements e JOIN application_pages p ON p.project_id = e.project_id " +
                "AND p.id = e.page_id WHERE e.project_id = :p AND e.id = :id",
            p(projectId).addValue("id", elementId.toString())
        );
        if (old.isEmpty()) return Optional.empty();
        Map<String, Object> o = old.get(0);
        if (
            o.get("page_exploration") != null &&
            o.get("page_exploration").equals(o.get("last_exploration_id"))
        ) {
            return Optional.empty(); // still present in the latest observation of its page
        }
        String name = ChangeClassifier.normalize((String) o.get("name"));
        Map<String, Object> rules = rules((String) o.get("attrs"));
        List<Replacement> found = new ArrayList<>();
        jdbc.query(
            "SELECT id, role, name, locator, CAST(attributes AS CHAR) attrs FROM ui_elements WHERE project_id = :p AND page_id = :page " +
                "AND kind = :kind AND id <> :id AND last_seen_at > :seen AND last_exploration_id = :latest",
            p(projectId)
                .addValue("page", o.get("page_id"))
                .addValue("kind", o.get("kind"))
                .addValue("id", elementId.toString())
                .addValue("seen", o.get("last_seen_at"))
                .addValue("latest", o.get("page_exploration")),
            rs -> {
                List<String> checks = new ArrayList<>();
                if (
                    o.get("role") != null &&
                    rs.getString("role") != null &&
                    !o.get("role").equals(rs.getString("role"))
                ) return;
                checks.add("same page and element kind");
                if (
                    o.get("role") != null &&
                    o.get("role").equals(rs.getString("role"))
                ) checks.add("same role");
                if (
                    !name.equals(
                        ChangeClassifier.normalize(rs.getString("name"))
                    )
                ) return;
                checks.add(
                    name.isEmpty() ? "both unnamed" : "same accessible name"
                );
                if (!rules.equals(rules(rs.getString("attrs")))) return;
                checks.add("same validation rules");
                found.add(
                    new Replacement(
                        UUID.fromString(rs.getString("id")),
                        rs.getString("locator"),
                        UUID.fromString(o.get("page_id").toString()),
                        "HIGH",
                        checks
                    )
                );
            }
        );
        if (found.isEmpty()) return Optional.empty();
        Replacement r = found.get(0);
        boolean strong =
            found.size() == 1 &&
            !name.isEmpty() &&
            r.checks().contains("same role");
        return Optional.of(
            new Replacement(
                r.elementId(),
                r.locator(),
                r.pageId(),
                strong ? "HIGH" : "MEDIUM",
                r.checks()
            )
        );
    }

    /** The locator of a graph element (null when unknown). */
    public String locator(UUID projectId, UUID elementId) {
        List<String> l = jdbc.queryForList(
            "SELECT locator FROM ui_elements WHERE project_id = :p AND id = :id",
            p(projectId).addValue("id", elementId.toString()),
            String.class
        );
        return l.isEmpty() ? null : l.get(0);
    }

    // --- internals ----------------------------------------------------------------------------------------------

    private static final String SUMMARY =
        "SELECT r.id, r.environment_id, r.app_role, r.snapshot_id, r.baseline_snapshot_id, r.exploration_state, r.state, " +
        "CAST(r.counts AS CHAR) counts, r.regeneration, r.regeneration_note, r.script_run_id, CAST(r.affected_modules AS CHAR) modules, " +
        "r.created_at, r.processed_at, r.project_id FROM change_reports r ";

    private ReportSummary summary(ResultSet rs, int n) throws SQLException {
        return new ReportSummary(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("environment_id")),
            rs.getString("app_role"),
            UUID.fromString(rs.getString("snapshot_id")),
            uuid(rs.getString("baseline_snapshot_id")),
            rs.getString("exploration_state"),
            rs.getString("state"),
            read(
                rs.getString("counts"),
                new TypeReference<Map<String, Integer>>() {}
            ),
            rs.getString("regeneration"),
            rs.getString("regeneration_note"),
            uuid(rs.getString("script_run_id")),
            rs.getString("modules") == null
                ? List.of()
                : read(
                      rs.getString("modules"),
                      new TypeReference<List<UUID>>() {}
                  ),
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("processed_at") == null
                ? null
                : rs.getTimestamp("processed_at").toInstant()
        );
    }

    private List<ChangeItem> items(UUID reportId) {
        return jdbc.query(
            "SELECT id, classification, target_kind, ref_id, previous_ref_id, module_id, summary, confidence, verified, affects_scripts, " +
                "CAST(before_state AS CHAR) b, CAST(after_state AS CHAR) a, CAST(impacted_cases AS CHAR) cases FROM change_items " +
                "WHERE report_id = :r ORDER BY affects_scripts DESC, classification, summary LIMIT 2000",
            new MapSqlParameterSource("r", reportId.toString()),
            (rs, n) ->
                new ChangeItem(
                    UUID.fromString(rs.getString("id")),
                    rs.getString("classification"),
                    rs.getString("target_kind"),
                    uuid(rs.getString("ref_id")),
                    uuid(rs.getString("previous_ref_id")),
                    uuid(rs.getString("module_id")),
                    rs.getString("summary"),
                    rs.getString("confidence"),
                    rs.getBoolean("verified"),
                    rs.getBoolean("affects_scripts"),
                    rs.getString("b") == null
                        ? null
                        : read(
                              rs.getString("b"),
                              new TypeReference<Map<String, Object>>() {}
                          ),
                    rs.getString("a") == null
                        ? null
                        : read(
                              rs.getString("a"),
                              new TypeReference<Map<String, Object>>() {}
                          ),
                    rs.getString("cases") == null
                        ? List.of()
                        : read(
                              rs.getString("cases"),
                              new TypeReference<List<UUID>>() {}
                          )
                )
        );
    }

    private List<Item> items(UUID projectId, UUID snapshotId) {
        return jdbc.query(
            "SELECT item_kind, item_key, ref_id, module_id, page_key, fingerprint, CAST(detail AS CHAR) detail FROM graph_snapshot_items " +
                "WHERE project_id = :p AND snapshot_id = :s",
            p(projectId).addValue("s", snapshotId.toString()),
            (rs, n) ->
                new Item(
                    Kind.valueOf(rs.getString(1)),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getString(5),
                    rs.getString(6),
                    read(
                        rs.getString(7),
                        new TypeReference<Map<String, Object>>() {}
                    )
                )
        );
    }

    /** Test cases linked to each graph row a change refers to (archived cases excluded). */
    private Map<String, List<UUID>> impacted(
        UUID projectId,
        List<Change> changes
    ) {
        Map<String, Set<String>> byKind = new HashMap<>();
        for (Change c : changes) {
            String kind = switch (c.targetKind()) {
                case PAGE, ACCESS -> "PAGE";
                case ELEMENT -> "UI_ELEMENT";
                case ENDPOINT -> "API_ENDPOINT";
                case MODULE -> "MODULE";
                case NAVIGATION -> null;
            };
            if (kind == null) continue;
            if (c.refId() != null) byKind
                .computeIfAbsent(kind, k -> new LinkedHashSet<>())
                .add(c.refId());
            if (c.previousRefId() != null) byKind
                .computeIfAbsent(kind, k -> new LinkedHashSet<>())
                .add(c.previousRefId());
        }
        Map<String, List<UUID>> out = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : byKind.entrySet()) {
            List<String> ids = new ArrayList<>(e.getValue());
            for (int i = 0; i < ids.size(); i += 500) {
                jdbc.query(
                    "SELECT l.target_id, l.test_case_id FROM test_case_links l JOIN test_cases c ON c.project_id = l.project_id " +
                        "AND c.id = l.test_case_id WHERE l.project_id = :p AND l.target_kind = :kind AND l.target_id IN (:ids) " +
                        "AND c.status <> 'ARCHIVED'",
                    p(projectId)
                        .addValue("kind", e.getKey())
                        .addValue(
                            "ids",
                            ids.subList(i, Math.min(ids.size(), i + 500))
                        ),
                    rs -> {
                        out.computeIfAbsent(rs.getString(1), k ->
                            new ArrayList<>()
                        ).add(UUID.fromString(rs.getString(2)));
                    }
                );
            }
        }
        return out;
    }

    private static List<UUID> casesFor(
        Map<String, List<UUID>> impacted,
        Change c
    ) {
        Set<UUID> cases = new LinkedHashSet<>();
        if (c.refId() != null) cases.addAll(
            impacted.getOrDefault(c.refId(), List.of())
        );
        if (c.previousRefId() != null) cases.addAll(
            impacted.getOrDefault(c.previousRefId(), List.of())
        );
        return List.copyOf(cases);
    }

    private Map<String, Object> rules(String attributes) {
        Map<String, Object> out = new TreeMap<>();
        if (attributes == null || attributes.isBlank()) return out;
        Map<String, Object> attrs = read(
            attributes,
            new TypeReference<Map<String, Object>>() {}
        );
        if (attrs == null) return out;
        for (String k : ChangeClassifier.RULE_ATTRIBUTES)
            if (attrs.containsKey(k) && attrs.get(k) != null) out.put(
                k,
                attrs.get(k).toString()
            );
        return out;
    }

    private String headings(String value) {
        if (value == null || value.isBlank()) return "";
        List<Object> list = read(value, new TypeReference<List<Object>>() {});
        return list == null
            ? ""
            : String.join(" | ", list.stream().map(String::valueOf).toList());
    }

    /** Key order and array order do not matter for a response shape. */
    private String canonical(String shape) {
        Object tree = read(shape, new TypeReference<Object>() {});
        return write(sort(tree));
    }

    private static Object sort(Object node) {
        if (node instanceof Map<?, ?> m) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : m.entrySet())
                sorted.put(String.valueOf(e.getKey()), sort(e.getValue()));
            return sorted;
        }
        if (node instanceof List<?> l) {
            List<String> parts = new ArrayList<>();
            for (Object o : l) parts.add(String.valueOf(sort(o)));
            parts.sort(null);
            return parts;
        }
        return node;
    }

    private static Optional<String> host(String url) {
        if (
            url == null || url.isBlank() || "null".equals(url)
        ) return Optional.empty();
        try {
            String h = URI.create(url.trim()).getHost();
            return h == null
                ? Optional.empty()
                : Optional.of(h.toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private <T> T read(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Stored change detection data is unreadable",
                e
            );
        }
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Change detection data is not serialisable",
                e
            );
        }
    }

    private static UUID uuid(String v) {
        return v == null ? null : UUID.fromString(v);
    }

    private static MapSqlParameterSource p(UUID projectId) {
        return new MapSqlParameterSource("p", projectId.toString());
    }
}
