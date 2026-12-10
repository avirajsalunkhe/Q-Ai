package com.qai.orchestration;

import com.qai.audit.AuditService.Actor;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.web.PageResponse;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.domain.JobEntity;
import com.qai.orchestration.domain.JobRepository;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiPredicate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Jobs as seen by project members (dashboard, AI Studio, execution pages). The permission depends on the job type
 * family: exploration.* needs exploration.read/run, generation-type families generation.read/run, execution.*
 * execution.read/run, anything else project.read/update. Jobs of other projects are reported as not found.
 */
@Service
public class ProjectJobService {

    /** Read and control permission per job type family (segment before the first dot). */
    static final Map<String, Permission[]> FAMILIES = Map.of(
        "exploration",
        new Permission[] {
            Permission.EXPLORATION_READ,
            Permission.EXPLORATION_RUN,
        },
        "discovery",
        new Permission[] {
            Permission.EXPLORATION_READ,
            Permission.EXPLORATION_RUN,
        },
        "generation",
        new Permission[] {
            Permission.GENERATION_READ,
            Permission.GENERATION_RUN,
        },
        "script",
        new Permission[] {
            Permission.GENERATION_READ,
            Permission.GENERATION_RUN,
        },
        "validation",
        new Permission[] {
            Permission.GENERATION_READ,
            Permission.GENERATION_RUN,
        },
        "publication",
        new Permission[] {
            Permission.GENERATION_READ,
            Permission.GENERATION_RUN,
        },
        "execution",
        new Permission[] { Permission.EXECUTION_READ, Permission.EXECUTION_RUN }
    );

    /** A job plus whether an active worker can currently run it (contract: listing ProjectJob). */
    public record ProjectJobView(JobView job, boolean workerAvailable) {}

    private final JobRepository jobs;
    private final JobService jobService;
    private final WorkerRegistry workers;
    private final ProjectAccess access;

    public ProjectJobService(
        JobRepository jobs,
        JobService jobService,
        WorkerRegistry workers,
        ProjectAccess access
    ) {
        this.jobs = jobs;
        this.jobService = jobService;
        this.workers = workers;
        this.access = access;
    }

    static String family(String type) {
        int dot = type.indexOf('.');
        return dot < 0 ? type : type.substring(0, dot);
    }

    static Permission readPermission(String type) {
        Permission[] p = FAMILIES.get(family(type));
        return p == null ? Permission.PROJECT_READ : p[0];
    }

    static Permission controlPermission(String type) {
        Permission[] p = FAMILIES.get(family(type));
        return p == null ? Permission.PROJECT_UPDATE : p[1];
    }

    /**
     * Lists the project's jobs, newest first. With {@code family}, only that family (requires its read
     * permission); without, every family the caller may read.
     */
    @Transactional(readOnly = true)
    public PageResponse<ProjectJobView> list(
        UUID projectId,
        String family,
        Set<JobState> states,
        Integer page,
        Integer size
    ) {
        access.require(projectId, Permission.PROJECT_READ);
        List<String> families = new ArrayList<>();
        boolean includeOther;
        if (family != null) {
            access.require(projectId, readPermission(family + ".x"));
            families.add(family);
            includeOther = false;
        } else {
            Set<Permission> mine = access.permissionsIn(projectId);
            FAMILIES.forEach((f, p) -> {
                if (mine.contains(p[0])) {
                    families.add(f);
                }
            });
            includeOther = true;
        }
        if (families.isEmpty()) {
            families.add("-");
        }
        Set<JobState> stateFilter =
            states == null || states.isEmpty()
                ? EnumSet.allOf(JobState.class)
                : states;
        Page<JobEntity> result = jobs.findForProject(
            projectId,
            stateFilter,
            families,
            includeOther,
            FAMILIES.keySet(),
            PageResponse.request(
                page,
                size,
                Sort.by(Sort.Direction.DESC, "createdAt")
            )
        );
        BiPredicate<String, String> capable = workers.capabilitySnapshot();
        return PageResponse.of(result, j -> view(j, capable));
    }

    @Transactional(readOnly = true)
    public ProjectJobView get(UUID projectId, UUID jobId) {
        access.require(projectId, Permission.PROJECT_READ);
        JobEntity job = owned(projectId, jobId);
        access.require(projectId, readPermission(job.getType()));
        return view(job, workers.capabilitySnapshot());
    }

    public ProjectJobView cancel(UUID projectId, UUID jobId) {
        Actor actor = authorizeControl(projectId, jobId);
        return withWorker(jobService.cancel(jobId, actor));
    }

    public ProjectJobView pause(UUID projectId, UUID jobId) {
        Actor actor = authorizeControl(projectId, jobId);
        return withWorker(jobService.pause(jobId, actor));
    }

    public ProjectJobView resume(UUID projectId, UUID jobId) {
        Actor actor = authorizeControl(projectId, jobId);
        return withWorker(jobService.resume(jobId, actor));
    }

    private Actor authorizeControl(UUID projectId, UUID jobId) {
        QaiPrincipal principal = access.require(
            projectId,
            Permission.PROJECT_READ
        );
        JobEntity job = owned(projectId, jobId);
        access.require(projectId, controlPermission(job.getType()));
        return Actor.user(principal.userId());
    }

    private JobEntity owned(UUID projectId, UUID jobId) {
        return jobs
            .findById(jobId)
            .filter(j -> projectId.equals(j.getProjectId()))
            .orElseThrow(() -> QaiException.notFound("Job", jobId));
    }

    private ProjectJobView withWorker(JobView job) {
        return new ProjectJobView(
            job,
            workers.capabilitySnapshot().test(job.queue(), job.type())
        );
    }

    private static ProjectJobView view(
        JobEntity job,
        BiPredicate<String, String> capable
    ) {
        return new ProjectJobView(
            JobService.toView(job),
            capable.test(job.getQueue(), job.getType())
        );
    }
}
