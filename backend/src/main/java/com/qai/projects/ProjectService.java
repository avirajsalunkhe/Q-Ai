package com.qai.projects;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.authorization.DefaultRoles;
import com.qai.authorization.MembershipService;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.net.UrlPolicy;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.web.PageResponse;
import com.qai.projects.ProjectPolicies.ExecutionPolicy;
import com.qai.projects.ProjectPolicies.GenerationPolicy;
import com.qai.projects.domain.ProjectEntity;
import com.qai.projects.domain.ProjectRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Projects: the isolation boundary. Permission checks happen in the web layer through {@code ProjectAccess}; the
 * methods here assume the caller is authorized. Archived projects are read-only.
 */
@Service
public class ProjectService {

    private static final Pattern KEY = Pattern.compile(
        "^[a-z0-9][a-z0-9-]{1,62}$"
    );
    private static final int MAX_DOMAINS = 50;

    /** Partial update; null fields stay unchanged. */
    public record ProjectUpdate(
        String name,
        String description,
        String applicationName,
        String applicationDescription,
        List<String> allowedDomains,
        ExecutionPolicy executionPolicy,
        GenerationPolicy generationPolicy,
        Integer artifactRetentionDays,
        Long aiMonthlyTokenLimit,
        BigDecimal aiMonthlyCostLimitUsd
    ) {}

    private final ProjectRepository projects;
    private final MembershipService memberships;
    private final AuditService audit;
    private final Clock clock;

    public ProjectService(
        ProjectRepository projects,
        MembershipService memberships,
        AuditService audit,
        Clock clock
    ) {
        this.projects = projects;
        this.memberships = memberships;
        this.audit = audit;
        this.clock = clock;
    }

    /** Projects the user is a member of (all projects for a SUPER_ADMIN). */
    @Transactional(readOnly = true)
    public PageResponse<ProjectView> listFor(
        QaiPrincipal user,
        boolean includeArchived,
        Integer page,
        Integer size
    ) {
        var request = PageResponse.request(page, size, Sort.by("name"));
        Page<ProjectEntity> result;
        if (user.isSuperAdmin()) {
            result = includeArchived
                ? projects.findAll(request)
                : projects.findByStatus(ProjectEntity.ACTIVE, request);
        } else {
            List<UUID> ids = memberships.projectIdsOf(user.userId());
            if (ids.isEmpty()) {
                return new PageResponse<>(
                    List.of(),
                    request.getPageNumber(),
                    request.getPageSize(),
                    0
                );
            }
            result = includeArchived
                ? projects.findByIdIn(ids, request)
                : projects.findByIdInAndStatus(
                      ids,
                      ProjectEntity.ACTIVE,
                      request
                  );
        }
        return PageResponse.of(result, ProjectService::view);
    }

    /** Creates a project; the creator becomes its first PROJECT_ADMIN. */
    @Transactional
    public ProjectView create(
        String key,
        String name,
        String description,
        UUID actor
    ) {
        String k = key.trim().toLowerCase(java.util.Locale.ROOT);
        if (!KEY.matcher(k).matches()) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Project key must match " + KEY.pattern()
            );
        }
        if (projects.existsByKey(k)) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "Project key '" + k + "' is already used"
            );
        }
        Instant now = now();
        ProjectEntity project = ProjectEntity.create(
            Ids.newId(),
            k,
            name.trim(),
            description,
            actor,
            now
        );
        projects.saveAndFlush(project);
        memberships.put(
            project.getId(),
            actor,
            DefaultRoles.PROJECT_ADMIN,
            actor
        );
        audit.record(
            Actor.user(actor),
            "project.create",
            "PROJECT",
            project.getId().toString(),
            project.getId(),
            Outcome.SUCCESS,
            Map.of("key", k)
        );
        return view(project);
    }

    @Transactional(readOnly = true)
    public ProjectView get(UUID projectId) {
        return view(load(projectId));
    }

    @Transactional
    public ProjectView update(UUID projectId, ProjectUpdate u, UUID actor) {
        ProjectEntity p = load(projectId);
        p.requireActive();
        if (u.name() != null) {
            p.setName(requireText(u.name(), "name", 200));
        }
        if (u.description() != null) {
            p.setDescription(u.description());
        }
        if (u.applicationName() != null) {
            p.setApplicationName(
                u.applicationName().isBlank()
                    ? null
                    : requireText(u.applicationName(), "applicationName", 200)
            );
        }
        if (u.applicationDescription() != null) {
            p.setApplicationDescription(
                u.applicationDescription().isBlank()
                    ? null
                    : u.applicationDescription()
            );
        }
        if (u.allowedDomains() != null) {
            if (u.allowedDomains().size() > MAX_DOMAINS) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "At most " + MAX_DOMAINS + " allowed domains"
                );
            }
            LinkedHashSet<String> domains = new LinkedHashSet<>();
            u.allowedDomains().forEach(d ->
                domains.add(UrlPolicy.normalizeDomainPattern(d))
            );
            p.setAllowedDomains(List.copyOf(domains));
        }
        if (u.executionPolicy() != null) {
            p.setExecutionPolicy(u.executionPolicy().withDefaults());
        }
        if (u.generationPolicy() != null) {
            p.setGenerationPolicy(u.generationPolicy().withDefaults());
        }
        if (u.artifactRetentionDays() != null) {
            if (
                u.artifactRetentionDays() < 1 ||
                u.artifactRetentionDays() > 3650
            ) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "artifactRetentionDays must be between 1 and 3650"
                );
            }
            p.setArtifactRetentionDays(u.artifactRetentionDays());
        }
        if (u.aiMonthlyTokenLimit() != null) {
            p.setAiMonthlyTokenLimit(
                u.aiMonthlyTokenLimit() < 0 ? null : u.aiMonthlyTokenLimit()
            );
        }
        if (u.aiMonthlyCostLimitUsd() != null) {
            p.setAiMonthlyCostLimitUsd(
                u.aiMonthlyCostLimitUsd().signum() < 0
                    ? null
                    : u.aiMonthlyCostLimitUsd()
            );
        }
        p.touch(now());
        projects.flush();
        audit.record(
            Actor.user(actor),
            "project.update",
            "PROJECT",
            projectId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(p);
    }

    @Transactional
    public ProjectView archive(UUID projectId, UUID actor) {
        ProjectEntity p = load(projectId);
        p.archive(now());
        projects.flush();
        audit.record(
            Actor.user(actor),
            "project.archive",
            "PROJECT",
            projectId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(p);
    }

    @Transactional
    public ProjectView restore(UUID projectId, UUID actor) {
        ProjectEntity p = load(projectId);
        p.restore(now());
        projects.flush();
        audit.record(
            Actor.user(actor),
            "project.restore",
            "PROJECT",
            projectId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(p);
    }

    // --- for other modules ---------------------------------------------------------------------------------------

    /** 409 PROJECT_ARCHIVED unless the project is active; 404 if it does not exist. */
    @Transactional(readOnly = true)
    public void requireActive(UUID projectId) {
        load(projectId).requireActive();
    }

    @Transactional(readOnly = true)
    public List<String> allowedDomains(UUID projectId) {
        return load(projectId).getAllowedDomains();
    }

    @Transactional(readOnly = true)
    public ExecutionPolicy executionPolicy(UUID projectId) {
        return load(projectId).getExecutionPolicy();
    }

    private ProjectEntity load(UUID projectId) {
        return projects
            .findById(projectId)
            .orElseThrow(() -> QaiException.notFound("Project", projectId));
    }

    private static String requireText(String value, String field, int max) {
        String v = value.trim();
        if (v.isEmpty() || v.length() > max) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                field + " must be 1-" + max + " characters"
            );
        }
        return v;
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static ProjectView view(ProjectEntity p) {
        return new ProjectView(
            p.getId(),
            p.getKey(),
            p.getName(),
            p.getDescription(),
            p.getStatus(),
            p.getApplicationName(),
            p.getApplicationDescription(),
            p.getAllowedDomains(),
            p.getExecutionPolicy(),
            p.getGenerationPolicy(),
            p.getArtifactRetentionDays(),
            p.getAiMonthlyTokenLimit(),
            p.getAiMonthlyCostLimitUsd(),
            p.getArchivedAt(),
            p.getCreatedAt(),
            p.getUpdatedAt(),
            p.getVersion() == null ? 0 : p.getVersion()
        );
    }
}
