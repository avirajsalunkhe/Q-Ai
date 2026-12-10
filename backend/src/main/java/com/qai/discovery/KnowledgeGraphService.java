package com.qai.discovery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.discovery.DiscoveryContracts.ApiObservation;
import com.qai.discovery.DiscoveryContracts.ElementObservation;
import com.qai.discovery.DiscoveryContracts.LabelledLink;
import com.qai.discovery.DiscoveryContracts.PageObservation;
import com.qai.discovery.DiscoveryContracts.ResolvedPage;
import com.qai.events.EventDraft;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.ProjectEventLog;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application knowledge graph: turns sanitized page observations into canonical modules, pages, UI elements, API
 * endpoints, relationships and per-role access.
 *
 * <p>Module identity is the module id, never a folder or URL. Hierarchy comes from verified evidence — breadcrumbs,
 * then the active navigation path, then the user's requested module name for the start page — and route templates
 * are supporting evidence only. Resolution per hierarchy level: a ROUTE alias that is compatible with the verified
 * parent, else the ACTIVE child of the parent with the same slug, else an earlier NAME_PATH alias (a module that has
 * moved), else a new module. Weaker evidence never moves a module; a root placement is provisional and is corrected
 * when stronger evidence (breadcrumbs) or verified sub-navigation with a matching route prefix places it under a
 * parent. Ids never change: a correction updates {@code parent_module_id}; a sibling with the same slug is merged
 * into the older module ({@code status = MERGED}, {@code merged_into_id}).
 *
 * <p>All writes for a project are serialized by a lock on the project row, so concurrent explorations cannot create
 * duplicate modules or pages.
 */
@Service
public class KnowledgeGraphService {

    /** Evidence strength of a placement; a module is only moved by stronger evidence. */
    enum Source {
        ROUTE(0),
        REQUEST(1),
        NAVIGATION(2),
        BREADCRUMB(3),
        MANUAL(9);

        final int strength;

        Source(int strength) {
            this.strength = strength;
        }

        static Source of(String value) {
            try {
                return Source.valueOf(value);
            } catch (IllegalArgumentException | NullPointerException e) {
                return MANUAL;
            }
        }
    }

    /** Who and what is being explored. {@code appRole} is the tested application's role ("" when anonymous). */
    public record Scope(
        UUID projectId,
        UUID environmentId,
        UUID explorationId,
        Instant explorationStartedAt,
        String appRole,
        UUID authProfileId,
        String requestedModule,
        String startRoute
    ) {}

    private record Module(
        UUID id,
        UUID parentId,
        String slug,
        String name,
        String status,
        UUID mergedInto,
        Source source,
        Instant createdAt
    ) {}

    private record Item(String label, String route) {}

    private record Trail(List<Item> items, Source source) {}

    private static final class Counter {

        int created;
        int moved;
        final Set<UUID> createdIds = new LinkedHashSet<>();
    }

    static final int MAX_DEPTH = 20;
    private static final int MAX_SHAPE_CHARS = 8_000;
    private static final int MAX_STATUSES = 30;

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectEventLog events;
    private final ObjectMapper json;
    private final Clock clock;

    public KnowledgeGraphService(
        NamedParameterJdbcTemplate jdbc,
        ProjectEventLog events,
        ObjectMapper json,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.events = events;
        this.json = json;
        this.clock = clock;
    }

    /** Resolves a batch of observations of one exploration (caller has verified the job's lease). */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public List<ResolvedPage> resolve(
        Scope scope,
        List<PageObservation> pages
    ) {
        lockProject(scope.projectId());
        Instant now = clock.instant();
        List<ResolvedPage> out = new ArrayList<>();
        for (PageObservation page : pages) {
            out.add(resolveOne(scope, page, now));
        }
        return out;
    }

    // --- one page ------------------------------------------------------------------------------------------------

    private ResolvedPage resolveOne(
        Scope scope,
        PageObservation page,
        Instant now
    ) {
        String url = RouteKeys.canonicalUrl(page.url());
        if (url == null) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Page URL must be an absolute http(s) URL"
            );
        }
        String route = RouteKeys.routeKey(url);
        Counter counter = new Counter();
        Map<UUID, Module> cache = new HashMap<>();
        Module module = null;
        if ("VISIBLE".equals(page.access())) {
            Trail trail = trail(scope, page, route);
            if (!trail.items().isEmpty()) {
                module = resolveChain(scope, trail, counter, cache, now);
            } else {
                module = moduleByRoutePrefix(scope.projectId(), route, cache);
            }
            if (module != null) {
                adoptChildren(
                    scope,
                    module,
                    page.subNav(),
                    counter,
                    cache,
                    now
                );
            }
        }
        PageRow pageRow = upsertPage(scope, page, url, route, module, now);
        upsertUrl(scope.projectId(), pageRow.id(), url, now);
        int elements = upsertElements(
            scope,
            pageRow.id(),
            page.elements(),
            now
        );
        upsertApis(scope, pageRow.id(), page.apiCalls(), now);
        upsertLinks(scope, pageRow.id(), url, page.links(), now);
        linkEvidence(scope, pageRow.id(), page.evidenceIds(), now);
        upsertAccess(scope, pageRow.id(), page, elements, now);
        if (module != null) {
            touchModule(scope, module, counter, pageRow.changed(), now);
        }
        return new ResolvedPage(
            page.key(),
            pageRow.id(),
            module == null ? null : module.id(),
            module == null ? null : path(scope.projectId(), module, cache),
            module == null ? null : module.name(),
            pageRow.created(),
            counter.created,
            counter.moved
        );
    }

    /** Hierarchy evidence of a page, outermost first. The application root ("Home" -> "/") is not a module. */
    private Trail trail(Scope scope, PageObservation page, String route) {
        List<LabelledLink> crumbs = page.breadcrumbs();
        Source source = Source.BREADCRUMB;
        if (crumbs.isEmpty()) {
            crumbs = page.navPath();
            source = Source.NAVIGATION;
        }
        List<Item> items = new ArrayList<>();
        for (LabelledLink c : crumbs) {
            String label = RouteKeys.displayName(c.label());
            if (label.isEmpty()) {
                continue;
            }
            String r = c.url() == null ? null : RouteKeys.routeKey(c.url());
            if ("/".equals(r) && items.isEmpty() && crumbs.size() > 1) {
                continue;
            }
            items.add(new Item(label, "/".equals(r) ? null : r));
            if (items.size() >= MAX_DEPTH) {
                break;
            }
        }
        if (items.isEmpty()) {
            if (
                scope.requestedModule() != null &&
                !scope.requestedModule().isBlank() &&
                route.equals(scope.startRoute())
            ) {
                String name = RouteKeys.displayName(scope.requestedModule());
                return new Trail(
                    List.of(
                        new Item(
                            name,
                            RouteKeys.isDetailRoute(route) ? null : route
                        )
                    ),
                    Source.REQUEST
                );
            }
            return new Trail(List.of(), source);
        }
        Item last = items.get(items.size() - 1);
        boolean lastIsCurrent =
            last.route() == null || last.route().equals(route);
        if (lastIsCurrent && RouteKeys.isDetailRoute(route)) {
            // A detail page (e.g. /products/{id}) belongs to its parent module; its crumb is a record, not a module.
            if (items.size() > 1) {
                items.remove(items.size() - 1);
            } else {
                items.set(0, new Item(last.label(), null));
            }
        } else if (
            lastIsCurrent && last.route() == null && !"/".equals(route)
        ) {
            items.set(items.size() - 1, new Item(last.label(), route));
        }
        return new Trail(items, source);
    }

    private Module resolveChain(
        Scope scope,
        Trail trail,
        Counter counter,
        Map<UUID, Module> cache,
        Instant now
    ) {
        UUID projectId = scope.projectId();
        Module parent = null;
        for (Item item : trail.items()) {
            String slug = RouteKeys.slug(item.label());
            Module m = null;
            if (item.route() != null) {
                Module byRoute = byAlias(
                    projectId,
                    "ROUTE",
                    item.route(),
                    cache
                );
                if (
                    byRoute != null &&
                    compatible(byRoute, parent, trail.source())
                ) {
                    m = byRoute;
                }
            }
            if (m == null) {
                m = activeChild(projectId, parent, slug, cache);
            }
            if (m == null) {
                String namePath =
                    (parent == null
                        ? ""
                        : path(projectId, parent, cache) + "/") + slug;
                Module byPath = byAlias(
                    projectId,
                    "NAME_PATH",
                    namePath,
                    cache
                );
                if (
                    byPath != null && compatible(byPath, parent, trail.source())
                ) {
                    m = byPath;
                }
            }
            if (m != null) {
                m = place(
                    scope,
                    m,
                    parent,
                    trail.source(),
                    false,
                    counter,
                    cache,
                    now
                );
            } else {
                m = create(
                    scope,
                    parent,
                    item.label(),
                    slug,
                    trail.source(),
                    counter,
                    cache,
                    now
                );
            }
            if (item.route() != null) {
                addAlias(projectId, m.id(), "ROUTE", item.route(), now);
            }
            addAlias(
                projectId,
                m.id(),
                "NAME_PATH",
                path(projectId, m, cache),
                now
            );
            parent = m;
        }
        return parent;
    }

    /**
     * Whether a module found by alias may be used at this position. A module under a different parent is only used
     * when this evidence may correct its placement; otherwise the shared alias (e.g. two "Settings" pages served
     * by one route) must not merge different branches.
     */
    private boolean compatible(Module m, Module parent, Source source) {
        UUID wanted = parent == null ? null : parent.id();
        if (Objects.equals(m.parentId(), wanted) || parent == null) {
            return true;
        }
        if (m.source() == Source.MANUAL) {
            return false;
        }
        return m.parentId() == null
            ? source.strength >= m.source().strength
            : source.strength > m.source().strength;
    }

    /** Puts m under parent when the evidence allows it; returns the module that now holds the position. */
    private Module place(
        Scope scope,
        Module m,
        Module parent,
        Source source,
        boolean verifiedSubNavigation,
        Counter counter,
        Map<UUID, Module> cache,
        Instant now
    ) {
        UUID projectId = scope.projectId();
        UUID wanted = parent == null ? null : parent.id();
        if (Objects.equals(m.parentId(), wanted) || parent == null) {
            return m; // same place, or a trail that starts mid-hierarchy: keep the known placement
        }
        boolean allowed =
            m.source() != Source.MANUAL &&
            (verifiedSubNavigation
                ? m.parentId() == null
                : m.parentId() == null
                  ? source.strength >= m.source().strength
                  : source.strength > m.source().strength);
        if (!allowed || isAncestorOrSelf(projectId, m.id(), parent, cache)) {
            event(
                scope,
                "discovery.hierarchy_conflict",
                EventSeverity.WARN,
                "Kept module " +
                    m.name() +
                    " in place: new evidence places it under " +
                    parent.name(),
                m.name(),
                Map.of("moduleId", m.id().toString(), "evidence", source.name())
            );
            return m;
        }
        Module twin = activeChild(projectId, parent, m.slug(), cache);
        if (twin != null && !twin.id().equals(m.id())) {
            return merge(scope, m, twin, parent, source, counter, cache, now);
        }
        jdbc.update(
            "UPDATE application_modules SET parent_module_id = :parent, hierarchy_source = :src, updated_at = :now, " +
                "version = version + 1 WHERE project_id = :p AND id = :id",
            params(projectId)
                .addValue("parent", parent.id().toString())
                .addValue("src", source.name())
                .addValue("now", Timestamp.from(now))
                .addValue("id", m.id().toString())
        );
        Module moved = new Module(
            m.id(),
            parent.id(),
            m.slug(),
            m.name(),
            m.status(),
            null,
            source,
            m.createdAt()
        );
        cache.put(moved.id(), moved);
        counter.moved++;
        addAlias(
            projectId,
            moved.id(),
            "NAME_PATH",
            path(projectId, moved, cache),
            now
        );
        event(
            scope,
            "discovery.module_moved",
            EventSeverity.INFO,
            "Module " +
                m.name() +
                " placed under " +
                parent.name() +
                " (" +
                source.name().toLowerCase() +
                " evidence)",
            m.name(),
            Map.of(
                "moduleId",
                m.id().toString(),
                "parentModuleId",
                parent.id().toString()
            )
        );
        return moved;
    }

    /**
     * Two ACTIVE modules claim the same logical position: the older one keeps its id; pages, test cases, aliases
     * and children of the other move to it and the other becomes MERGED. Returns the survivor, placed under parent.
     */
    private Module merge(
        Scope scope,
        Module a,
        Module b,
        Module parent,
        Source source,
        Counter counter,
        Map<UUID, Module> cache,
        Instant now
    ) {
        UUID projectId = scope.projectId();
        boolean aOlder =
            a.createdAt().isBefore(b.createdAt()) ||
            (a.createdAt().equals(b.createdAt()) &&
                a.id().toString().compareTo(b.id().toString()) < 0);
        Module survivor = aOlder ? a : b;
        Module loser = aOlder ? b : a;
        absorb(scope, survivor, loser, cache, now, 0);
        Module placed = survivor;
        if (!Objects.equals(survivor.parentId(), parent.id())) {
            jdbc.update(
                "UPDATE application_modules SET parent_module_id = :parent, hierarchy_source = :src, updated_at = :now, " +
                    "version = version + 1 WHERE project_id = :p AND id = :id",
                params(projectId)
                    .addValue("parent", parent.id().toString())
                    .addValue("src", source.name())
                    .addValue("now", Timestamp.from(now))
                    .addValue("id", survivor.id().toString())
            );
            placed = new Module(
                survivor.id(),
                parent.id(),
                survivor.slug(),
                survivor.name(),
                survivor.status(),
                null,
                source,
                survivor.createdAt()
            );
            cache.put(placed.id(), placed);
        }
        counter.moved++;
        addAlias(
            projectId,
            placed.id(),
            "NAME_PATH",
            path(projectId, placed, cache),
            now
        );
        return placed;
    }

    private void absorb(
        Scope scope,
        Module survivor,
        Module loser,
        Map<UUID, Module> cache,
        Instant now,
        int depth
    ) {
        UUID projectId = scope.projectId();
        if (depth > MAX_DEPTH) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Module hierarchy is too deep to merge"
            );
        }
        // Children of the loser: merge into a same-slug child of the survivor, otherwise re-parent.
        for (Module child : children(projectId, loser.id())) {
            Module twin = activeChild(projectId, survivor, child.slug(), cache);
            if (twin != null) {
                absorb(scope, twin, child, cache, now, depth + 1);
            } else {
                jdbc.update(
                    "UPDATE application_modules SET parent_module_id = :parent, updated_at = :now, version = version + 1 " +
                        "WHERE project_id = :p AND id = :id",
                    params(projectId)
                        .addValue("parent", survivor.id().toString())
                        .addValue("now", Timestamp.from(now))
                        .addValue("id", child.id().toString())
                );
                cache.remove(child.id());
            }
        }
        MapSqlParameterSource p = params(projectId)
            .addValue("survivor", survivor.id().toString())
            .addValue("loser", loser.id().toString())
            .addValue("now", Timestamp.from(now));
        jdbc.update(
            "UPDATE application_pages SET module_id = :survivor WHERE project_id = :p AND module_id = :loser",
            p
        );
        jdbc.update(
            "UPDATE test_cases SET module_id = :survivor WHERE project_id = :p AND module_id = :loser",
            p
        );
        jdbc.update(
            "UPDATE module_aliases SET module_id = :survivor WHERE project_id = :p AND module_id = :loser",
            p
        );
        jdbc.update(
            "UPDATE application_modules SET status = 'MERGED', merged_into_id = :survivor, updated_at = :now, " +
                "version = version + 1 WHERE project_id = :p AND id = :loser",
            p
        );
        cache.remove(loser.id());
        event(
            scope,
            "discovery.module_merged",
            EventSeverity.INFO,
            "Merged duplicate module " +
                loser.name() +
                " into " +
                survivor.name() +
                " (identity kept: " +
                survivor.id() +
                ")",
            survivor.name(),
            Map.of(
                "moduleId",
                survivor.id().toString(),
                "mergedModuleId",
                loser.id().toString()
            )
        );
    }

    /**
     * Verified sub-navigation of a module lists its children. A root-level module whose route sits under one of this
     * module's routes (canonical route relationship) and that appears in the sub-navigation is placed under it — the
     * "child explored before its parent" correction.
     */
    private void adoptChildren(
        Scope scope,
        Module module,
        List<LabelledLink> subNav,
        Counter counter,
        Map<UUID, Module> cache,
        Instant now
    ) {
        if (subNav == null || subNav.isEmpty()) {
            return;
        }
        UUID projectId = scope.projectId();
        List<String> ownRoutes = jdbc.queryForList(
            "SELECT alias FROM module_aliases WHERE project_id = :p AND module_id = :m AND kind = 'ROUTE'",
            params(projectId).addValue("m", module.id().toString()),
            String.class
        );
        if (ownRoutes.isEmpty()) {
            return;
        }
        for (LabelledLink link : subNav) {
            if (link.url() == null) {
                continue;
            }
            String r = RouteKeys.routeKey(link.url());
            if (r == null || "/".equals(r)) {
                continue;
            }
            boolean underModule = ownRoutes
                .stream()
                .anyMatch(own -> !"/".equals(own) && r.startsWith(own + "/"));
            if (!underModule) {
                continue;
            }
            Module child = byAlias(projectId, "ROUTE", r, cache);
            if (
                child == null ||
                child.id().equals(module.id()) ||
                child.parentId() != null
            ) {
                continue;
            }
            place(
                scope,
                child,
                module,
                Source.NAVIGATION,
                true,
                counter,
                cache,
                now
            );
        }
    }

    /** Existing module for a page without hierarchy evidence: the longest ROUTE alias prefix (supporting evidence). */
    private Module moduleByRoutePrefix(
        UUID projectId,
        String route,
        Map<UUID, Module> cache
    ) {
        String candidate = route.contains("#")
            ? route.substring(0, route.indexOf('#'))
            : route;
        while (
            candidate != null && !candidate.isEmpty() && !"/".equals(candidate)
        ) {
            Module m = byAlias(projectId, "ROUTE", candidate, cache);
            if (m != null) {
                return m;
            }
            int cut = candidate.lastIndexOf('/');
            candidate = cut <= 0 ? null : candidate.substring(0, cut);
        }
        return null;
    }

    private Module create(
        Scope scope,
        Module parent,
        String name,
        String slug,
        Source source,
        Counter counter,
        Map<UUID, Module> cache,
        Instant now
    ) {
        UUID projectId = scope.projectId();
        UUID id = Ids.newId();
        String key = uniqueModuleKey(projectId, slug);
        Timestamp ts = Timestamp.from(now);
        jdbc.update(
            "INSERT INTO application_modules (id, project_id, parent_module_id, module_key, slug, name, description, source, " +
                "hierarchy_source, status, change_status, last_explored_at, created_at, updated_at, version) VALUES " +
                "(:id, :p, :parent, :key, :slug, :name, NULL, 'DISCOVERED', :src, 'ACTIVE', 'NEW', :now, :now, :now, 0)",
            params(projectId)
                .addValue("id", id.toString())
                .addValue(
                    "parent",
                    parent == null ? null : parent.id().toString()
                )
                .addValue("key", key)
                .addValue("slug", slug)
                .addValue("name", name)
                .addValue("src", source.name())
                .addValue("now", ts)
        );
        Module m = new Module(
            id,
            parent == null ? null : parent.id(),
            slug,
            name,
            "ACTIVE",
            null,
            source,
            now
        );
        cache.put(id, m);
        counter.created++;
        counter.createdIds.add(id);
        event(
            scope,
            "discovery.module_created",
            EventSeverity.INFO,
            "Discovered module " +
                (parent == null ? "" : parent.name() + " / ") +
                name,
            name,
            Map.of("moduleId", id.toString(), "evidence", source.name())
        );
        return m;
    }

    private String uniqueModuleKey(UUID projectId, String slug) {
        String candidate = slug;
        for (int i = 2; ; i++) {
            Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM application_modules WHERE project_id = :p AND module_key = :k",
                params(projectId).addValue("k", candidate),
                Integer.class
            );
            if (n == null || n == 0) {
                return candidate;
            }
            String suffix = "_" + i;
            candidate =
                slug.substring(
                    0,
                    Math.min(
                        slug.length(),
                        RouteKeys.MAX_SLUG - suffix.length()
                    )
                ) + suffix;
        }
    }

    private void touchModule(
        Scope scope,
        Module module,
        Counter counter,
        boolean pageChanged,
        Instant now
    ) {
        String status;
        if (counter.createdIds.contains(module.id())) {
            status = "NEW";
        } else if (pageChanged) {
            status = "CHANGED";
        } else {
            status = null;
        }
        MapSqlParameterSource p = params(scope.projectId())
            .addValue("id", module.id().toString())
            .addValue("now", Timestamp.from(now))
            .addValue("start", Timestamp.from(scope.explorationStartedAt()));
        if (status != null) {
            jdbc.update(
                "UPDATE application_modules SET last_explored_at = :now, change_status = :status, updated_at = :now " +
                    "WHERE project_id = :p AND id = :id",
                p.addValue("status", status)
            );
        } else {
            // First visit of this exploration and nothing changed so far: UNCHANGED (NEW/CHANGED from this run stay).
            jdbc.update(
                "UPDATE application_modules SET change_status = CASE WHEN last_explored_at IS NULL OR last_explored_at < :start " +
                    "THEN 'UNCHANGED' ELSE change_status END, last_explored_at = :now, updated_at = :now " +
                    "WHERE project_id = :p AND id = :id",
                p
            );
        }
    }

    // --- pages, elements, endpoints, edges ----------------------------------------------------------------------

    private record PageRow(UUID id, boolean created, boolean changed) {}

    private PageRow upsertPage(
        Scope scope,
        PageObservation page,
        String url,
        String route,
        Module module,
        Instant now
    ) {
        UUID projectId = scope.projectId();
        String routeSha = RouteKeys.sha256(route);
        String urlSha = RouteKeys.sha256(url);
        MapSqlParameterSource key = params(projectId)
            .addValue("env", scope.environmentId().toString())
            .addValue("route", routeSha)
            .addValue("url", urlSha);
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, dom_signature FROM application_pages WHERE project_id = :p AND environment_id = :env AND route_sha256 = :route",
            key
        );
        if (rows.isEmpty()) {
            // A row stored before route identity existed (Phase 4) for the same URL is adopted.
            rows = jdbc.queryForList(
                "SELECT id, dom_signature FROM application_pages WHERE project_id = :p AND environment_id = :env AND url_sha256 = :url",
                key
            );
        }
        if (
            rows.isEmpty() && module != null && "VISIBLE".equals(page.access())
        ) {
            // Another URL of the same logical page: same module, title and structure (e.g. /products and /catalog).
            rows = jdbc.queryForList(
                "SELECT id, dom_signature FROM application_pages WHERE project_id = :p AND environment_id = :env " +
                    "AND module_id = :m AND dom_signature = :sig AND title = :title LIMIT 1",
                key
                    .addValue("m", module.id().toString())
                    .addValue("sig", page.domSignature())
                    .addValue("title", truncate(page.title(), 500))
            );
        }
        MapSqlParameterSource values = params(projectId)
            .addValue("env", scope.environmentId().toString())
            .addValue("module", module == null ? null : module.id().toString())
            .addValue(
                "title",
                truncate(EvidenceRedactor.redact(page.title()), 500)
            )
            .addValue("sig", page.domSignature())
            .addValue("crumbs", toJson(page.breadcrumbs()))
            .addValue(
                "headings",
                toJson(
                    page.headings() == null
                        ? List.of()
                        : page
                              .headings()
                              .stream()
                              .map(EvidenceRedactor::redact)
                              .toList()
                )
            )
            .addValue("status", page.status())
            .addValue("x", scope.explorationId().toString())
            .addValue("now", Timestamp.from(now));
        if (rows.isEmpty()) {
            UUID id = Ids.newId();
            jdbc.update(
                "INSERT INTO application_pages (id, project_id, environment_id, module_id, url, url_sha256, route_key, route_sha256, " +
                    "title, dom_signature, breadcrumbs, headings, http_status, last_exploration_id, first_seen_at, last_seen_at, " +
                    "created_at, updated_at) VALUES (:id, :p, :env, :module, :url, :urlSha, :routeKey, :routeSha, :title, :sig, " +
                    "CAST(:crumbs AS JSON), CAST(:headings AS JSON), :status, :x, :now, :now, :now, :now)",
                values
                    .addValue("id", id.toString())
                    .addValue("url", url)
                    .addValue("urlSha", urlSha)
                    .addValue("routeKey", route)
                    .addValue("routeSha", routeSha)
            );
            return new PageRow(id, true, false);
        }
        UUID id = UUID.fromString((String) rows.get(0).get("id"));
        String previous = (String) rows.get(0).get("dom_signature");
        boolean changed =
            previous != null &&
            !previous.equals(page.domSignature()) &&
            "VISIBLE".equals(page.access());
        jdbc.update(
            "UPDATE application_pages SET module_id = COALESCE(:module, module_id), route_key = :routeKey, " +
                "route_sha256 = :routeSha, title = :title, dom_signature = :sig, breadcrumbs = CAST(:crumbs AS JSON), " +
                "headings = CAST(:headings AS JSON), http_status = :status, last_exploration_id = :x, last_seen_at = :now, " +
                "updated_at = :now WHERE project_id = :p AND id = :id",
            values
                .addValue("id", id.toString())
                .addValue("routeKey", route)
                .addValue("routeSha", routeSha)
        );
        return new PageRow(id, false, changed);
    }

    private void upsertUrl(
        UUID projectId,
        UUID pageId,
        String url,
        Instant now
    ) {
        jdbc.update(
            "INSERT INTO page_urls (id, project_id, page_id, url, url_sha256, first_seen_at, last_seen_at) " +
                "VALUES (:id, :p, :page, :url, :sha, :now, :now) ON DUPLICATE KEY UPDATE last_seen_at = VALUES(last_seen_at)",
            params(projectId)
                .addValue("id", Ids.newId().toString())
                .addValue("page", pageId.toString())
                .addValue("url", url)
                .addValue("sha", RouteKeys.sha256(url))
                .addValue("now", Timestamp.from(now))
        );
    }

    private int upsertElements(
        Scope scope,
        UUID pageId,
        List<ElementObservation> elements,
        Instant now
    ) {
        List<MapSqlParameterSource> batch = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (ElementObservation e : elements) {
            String key = RouteKeys.sha256(e.kind() + "|" + e.locator());
            if (!seen.add(key)) {
                continue;
            }
            batch.add(
                params(scope.projectId())
                    .addValue("id", Ids.newId().toString())
                    .addValue("page", pageId.toString())
                    .addValue("key", key)
                    .addValue("kind", e.kind())
                    .addValue("role", truncate(e.role(), 40))
                    .addValue(
                        "name",
                        truncate(EvidenceRedactor.redact(e.name()), 200)
                    )
                    .addValue(
                        "locator",
                        truncate(EvidenceRedactor.redact(e.locator()), 500)
                    )
                    .addValue(
                        "attrs",
                        e.attributes() == null
                            ? null
                            : toJson(redactAttributes(e.attributes()))
                    )
                    .addValue("safety", e.safety())
                    .addValue("revealed", truncate(e.revealedBy(), 500))
                    .addValue("x", scope.explorationId().toString())
                    .addValue("now", Timestamp.from(now))
            );
        }
        if (!batch.isEmpty()) {
            jdbc.batchUpdate(
                "INSERT INTO ui_elements (id, project_id, page_id, element_key, kind, role, name, locator, attributes, safety, " +
                    "revealed_by, first_seen_at, last_seen_at, last_exploration_id) VALUES (:id, :p, :page, :key, :kind, :role, " +
                    ":name, :locator, CAST(:attrs AS JSON), :safety, :revealed, :now, :now, :x) ON DUPLICATE KEY UPDATE " +
                    "role = VALUES(role), name = VALUES(name), attributes = VALUES(attributes), safety = VALUES(safety), " +
                    "revealed_by = VALUES(revealed_by), last_seen_at = VALUES(last_seen_at), last_exploration_id = VALUES(last_exploration_id)",
                batch.toArray(MapSqlParameterSource[]::new)
            );
        }
        return batch.size();
    }

    private static Map<String, Object> redactAttributes(
        Map<String, Object> attributes
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        attributes.forEach((k, v) -> {
            if (k != null && k.length() <= 64) {
                out.put(
                    k,
                    v instanceof String s
                        ? truncate(EvidenceRedactor.redact(s), 300)
                        : v
                );
            }
        });
        return out;
    }

    private void upsertApis(
        Scope scope,
        UUID pageId,
        List<ApiObservation> calls,
        Instant now
    ) {
        UUID projectId = scope.projectId();
        for (ApiObservation call : calls.subList(0, Math.min(calls.size(), 100))) {
            if (RouteKeys.canonicalUrl(call.url()) == null) {
                continue;
            }
            String canonical = RouteKeys.canonicalUrl(call.url());
            String host = RouteKeys.host(canonical);
            String route = RouteKeys.routeKey(canonical);
            String method = call.method().toUpperCase(java.util.Locale.ROOT);
            String sha = RouteKeys.sha256(method + "|" + host + "|" + route);
            MapSqlParameterSource p = params(projectId)
                .addValue("env", scope.environmentId().toString())
                .addValue("sha", sha);
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, statuses, blocked FROM api_endpoints WHERE project_id = :p AND environment_id = :env AND endpoint_sha256 = :sha",
                p
            );
            String shape = shapeJson(call.responseShape());
            boolean blocked = Boolean.TRUE.equals(call.blocked());
            UUID endpointId;
            if (rows.isEmpty()) {
                endpointId = Ids.newId();
                List<Integer> statuses = new ArrayList<>();
                statuses.add(call.status());
                jdbc.update(
                    "INSERT INTO api_endpoints (id, project_id, environment_id, method, host, route, endpoint_sha256, statuses, " +
                        "content_type, response_shape, blocked, first_seen_at, last_seen_at) VALUES (:id, :p, :env, :method, " +
                        ":host, :route, :sha, CAST(:statuses AS JSON), :ct, CAST(:shape AS JSON), :blocked, :now, :now)",
                    p
                        .addValue("id", endpointId.toString())
                        .addValue("method", method)
                        .addValue("host", truncate(host, 255))
                        .addValue("route", route)
                        .addValue("statuses", toJson(statuses))
                        .addValue("ct", truncate(call.contentType(), 127))
                        .addValue("shape", shape)
                        .addValue("blocked", blocked)
                        .addValue("now", Timestamp.from(now))
                );
            } else {
                endpointId = UUID.fromString((String) rows.get(0).get("id"));
                List<Integer> statuses = readStatuses(
                    rows.get(0).get("statuses")
                );
                if (
                    !statuses.contains(call.status()) &&
                    statuses.size() < MAX_STATUSES
                ) {
                    statuses.add(call.status());
                }
                boolean wasBlocked = toBoolean(rows.get(0).get("blocked"));
                jdbc.update(
                    "UPDATE api_endpoints SET statuses = CAST(:statuses AS JSON), content_type = COALESCE(:ct, content_type), " +
                        "response_shape = COALESCE(CAST(:shape AS JSON), response_shape), blocked = :blocked, last_seen_at = :now " +
                        "WHERE project_id = :p AND id = :id",
                    p
                        .addValue("id", endpointId.toString())
                        .addValue("statuses", toJson(statuses))
                        .addValue("ct", truncate(call.contentType(), 127))
                        .addValue("shape", shape)
                        .addValue("blocked", wasBlocked && blocked)
                        .addValue("now", Timestamp.from(now))
                );
            }
            edge(
                scope,
                "PAGE",
                pageId.toString(),
                "CALLS",
                "ENDPOINT",
                endpointId.toString(),
                now
            );
        }
    }

    private void upsertLinks(
        Scope scope,
        UUID pageId,
        String pageUrl,
        List<LabelledLink> links,
        Instant now
    ) {
        String host = RouteKeys.host(pageUrl);
        Set<String> targets = new LinkedHashSet<>();
        for (LabelledLink link : links) {
            if (link.url() == null) {
                continue;
            }
            String canonical = RouteKeys.canonicalUrl(link.url());
            if (
                canonical == null ||
                !Objects.equals(RouteKeys.host(canonical), host)
            ) {
                continue;
            }
            targets.add(RouteKeys.sha256(RouteKeys.routeKey(canonical)));
        }
        for (String target : targets) {
            edge(
                scope,
                "PAGE",
                pageId.toString(),
                "NAVIGATES_TO",
                "PAGE_ROUTE",
                target,
                now
            );
        }
    }

    private void linkEvidence(
        Scope scope,
        UUID pageId,
        List<UUID> evidenceIds,
        Instant now
    ) {
        if (evidenceIds.isEmpty()) {
            return;
        }
        List<String> ids = evidenceIds
            .stream()
            .map(UUID::toString)
            .distinct()
            .toList();
        List<String> owned = jdbc.queryForList(
            "SELECT id FROM exploration_evidence WHERE project_id = :p AND exploration_job_id = :x AND id IN (:ids)",
            params(scope.projectId())
                .addValue("x", scope.explorationId().toString())
                .addValue("ids", ids),
            String.class
        );
        if (owned.isEmpty()) {
            return;
        }
        jdbc.update(
            "UPDATE exploration_evidence SET page_id = :page WHERE project_id = :p AND id IN (:ids)",
            params(scope.projectId())
                .addValue("page", pageId.toString())
                .addValue("ids", owned)
        );
        for (String id : owned) {
            edge(
                scope,
                "PAGE",
                pageId.toString(),
                "EVIDENCED_BY",
                "EVIDENCE",
                id,
                now
            );
        }
    }

    private void upsertAccess(
        Scope scope,
        UUID pageId,
        PageObservation page,
        int elements,
        Instant now
    ) {
        jdbc.update(
            "INSERT INTO page_access (project_id, page_id, app_role, auth_profile_id, access, http_status, visible_elements, " +
                "last_exploration_id, last_seen_at) VALUES (:p, :page, :role, :profile, :access, :status, :elements, :x, :now) " +
                "ON DUPLICATE KEY UPDATE auth_profile_id = VALUES(auth_profile_id), access = VALUES(access), " +
                "http_status = VALUES(http_status), visible_elements = VALUES(visible_elements), " +
                "last_exploration_id = VALUES(last_exploration_id), last_seen_at = VALUES(last_seen_at)",
            params(scope.projectId())
                .addValue("page", pageId.toString())
                .addValue(
                    "role",
                    scope.appRole() == null
                        ? ""
                        : truncate(scope.appRole(), 100)
                )
                .addValue(
                    "profile",
                    scope.authProfileId() == null
                        ? null
                        : scope.authProfileId().toString()
                )
                .addValue("access", page.access())
                .addValue("status", page.status())
                .addValue("elements", elements)
                .addValue("x", scope.explorationId().toString())
                .addValue("now", Timestamp.from(now))
        );
    }

    private void edge(
        Scope scope,
        String fromKind,
        String from,
        String relation,
        String toKind,
        String to,
        Instant now
    ) {
        jdbc.update(
            "INSERT INTO graph_edges (id, project_id, from_kind, from_ref, relation, to_kind, to_ref, first_seen_at, last_seen_at, " +
                "last_exploration_id) VALUES (:id, :p, :fk, :from, :rel, :tk, :to, :now, :now, :x) ON DUPLICATE KEY UPDATE " +
                "last_seen_at = VALUES(last_seen_at), last_exploration_id = VALUES(last_exploration_id)",
            params(scope.projectId())
                .addValue("id", Ids.newId().toString())
                .addValue("fk", fromKind)
                .addValue("from", from)
                .addValue("rel", relation)
                .addValue("tk", toKind)
                .addValue("to", to)
                .addValue("now", Timestamp.from(now))
                .addValue("x", scope.explorationId().toString())
        );
    }

    // --- module lookups ----------------------------------------------------------------------------------------

    private void addAlias(
        UUID projectId,
        UUID moduleId,
        String kind,
        String alias,
        Instant now
    ) {
        if (alias == null || alias.isEmpty()) {
            return;
        }
        // First mapping wins: an alias is never silently re-pointed to another module.
        jdbc.update(
            "INSERT INTO module_aliases (id, project_id, module_id, kind, alias, alias_sha256, created_at, last_seen_at) " +
                "VALUES (:id, :p, :m, :kind, :alias, :sha, :now, :now) ON DUPLICATE KEY UPDATE " +
                "last_seen_at = IF(module_id = VALUES(module_id), VALUES(last_seen_at), last_seen_at)",
            params(projectId)
                .addValue("id", Ids.newId().toString())
                .addValue("m", moduleId.toString())
                .addValue("kind", kind)
                .addValue("alias", truncate(alias, 1000))
                .addValue("sha", RouteKeys.sha256(alias))
                .addValue("now", Timestamp.from(now))
        );
    }

    private Module byAlias(
        UUID projectId,
        String kind,
        String alias,
        Map<UUID, Module> cache
    ) {
        List<String> ids = jdbc.queryForList(
            "SELECT module_id FROM module_aliases WHERE project_id = :p AND kind = :kind AND alias_sha256 = :sha",
            params(projectId)
                .addValue("kind", kind)
                .addValue("sha", RouteKeys.sha256(alias)),
            String.class
        );
        if (ids.isEmpty()) {
            return null;
        }
        Module m = load(projectId, UUID.fromString(ids.get(0)), cache);
        return m == null ? null : followMerged(projectId, m, cache);
    }

    private Module followMerged(
        UUID projectId,
        Module m,
        Map<UUID, Module> cache
    ) {
        Module current = m;
        for (
            int i = 0;
            i < MAX_DEPTH &&
            "MERGED".equals(current.status()) &&
            current.mergedInto() != null;
            i++
        ) {
            Module next = load(projectId, current.mergedInto(), cache);
            if (next == null) {
                break;
            }
            current = next;
        }
        return "ACTIVE".equals(current.status()) ? current : null;
    }

    private Module activeChild(
        UUID projectId,
        Module parent,
        String slug,
        Map<UUID, Module> cache
    ) {
        List<String> ids = jdbc.queryForList(
            "SELECT id FROM application_modules WHERE project_id = :p AND parent_scope = :scope AND active_slug = :slug",
            params(projectId)
                .addValue("scope", parent == null ? "" : parent.id().toString())
                .addValue("slug", slug),
            String.class
        );
        return ids.isEmpty()
            ? null
            : load(projectId, UUID.fromString(ids.get(0)), cache);
    }

    private List<Module> children(UUID projectId, UUID parentId) {
        return jdbc
            .queryForList(
                "SELECT id FROM application_modules WHERE project_id = :p AND parent_module_id = :parent AND status = 'ACTIVE'",
                params(projectId).addValue("parent", parentId.toString()),
                String.class
            )
            .stream()
            .map(id -> load(projectId, UUID.fromString(id), new HashMap<>()))
            .filter(Objects::nonNull)
            .toList();
    }

    private boolean isAncestorOrSelf(
        UUID projectId,
        UUID candidate,
        Module node,
        Map<UUID, Module> cache
    ) {
        Module current = node;
        for (int i = 0; current != null && i <= MAX_DEPTH; i++) {
            if (current.id().equals(candidate)) {
                return true;
            }
            current =
                current.parentId() == null
                    ? null
                    : load(projectId, current.parentId(), cache);
        }
        return false;
    }

    /** Generated path: slugs from the root, joined by '/'. */
    private String path(
        UUID projectId,
        Module module,
        Map<UUID, Module> cache
    ) {
        List<String> parts = new ArrayList<>();
        Module current = module;
        for (int i = 0; current != null && i <= MAX_DEPTH; i++) {
            parts.add(0, current.slug());
            current =
                current.parentId() == null
                    ? null
                    : load(projectId, current.parentId(), cache);
        }
        return String.join("/", parts);
    }

    private Module load(UUID projectId, UUID id, Map<UUID, Module> cache) {
        Module cached = cache.get(id);
        if (cached != null) {
            return cached;
        }
        List<Module> rows = jdbc.query(
            "SELECT id, parent_module_id, slug, name, status, merged_into_id, hierarchy_source, created_at " +
                "FROM application_modules WHERE project_id = :p AND id = :id",
            params(projectId).addValue("id", id.toString()),
            (rs, n) ->
                new Module(
                    UUID.fromString(rs.getString("id")),
                    uuid(rs.getString("parent_module_id")),
                    rs.getString("slug"),
                    rs.getString("name"),
                    rs.getString("status"),
                    uuid(rs.getString("merged_into_id")),
                    Source.of(rs.getString("hierarchy_source")),
                    rs.getTimestamp("created_at").toInstant()
                )
        );
        if (rows.isEmpty()) {
            return null;
        }
        cache.put(id, rows.get(0));
        return rows.get(0);
    }

    // --- helpers ------------------------------------------------------------------------------------------------

    private void lockProject(UUID projectId) {
        List<String> locked = jdbc.queryForList(
            "SELECT id FROM projects WHERE id = :p FOR UPDATE",
            params(projectId),
            String.class
        );
        if (locked.isEmpty()) {
            throw QaiException.notFound("Project", projectId);
        }
    }

    private void event(
        Scope scope,
        String type,
        EventSeverity severity,
        String message,
        String moduleName,
        Map<String, Object> metadata
    ) {
        events.append(
            EventDraft.of(
                type,
                scope.projectId(),
                EventStage.EXPLORATION,
                severity,
                truncate(message, 2000)
            )
                .withJob(scope.explorationId())
                .withModule(moduleName)
                .withMetadata(metadata)
        );
    }

    private String shapeJson(Object shape) {
        if (shape == null) {
            return null;
        }
        String s = toJson(shape);
        return s.length() > MAX_SHAPE_CHARS ? null : s;
    }

    private List<Integer> readStatuses(Object raw) {
        if (raw == null) {
            return new ArrayList<>();
        }
        try {
            Integer[] values = json.readValue(raw.toString(), Integer[].class);
            return new ArrayList<>(java.util.Arrays.asList(values));
        } catch (JsonProcessingException e) {
            return new ArrayList<>();
        }
    }

    private static boolean toBoolean(Object raw) {
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof Number n) {
            return n.intValue() != 0;
        }
        return false;
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                "Cannot serialize knowledge graph value",
                e
            );
        }
    }

    private static MapSqlParameterSource params(UUID projectId) {
        return new MapSqlParameterSource().addValue("p", projectId.toString());
    }

    private static UUID uuid(String s) {
        return s == null ? null : UUID.fromString(s);
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
