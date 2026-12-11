package com.qai.events;

import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.events.domain.EventLogRepository;
import com.qai.events.domain.EventLogRepository.Filter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Project-scoped reads of the event log: history pages, export and live streams. Requires project.read. */
@Service
public class EventQueryService {

    public static final int MAX_PAGE = 500;
    public static final int MAX_EXPORT = 50_000;
    private static final int EXPORT_CHUNK = 1_000;

    private final EventLogRepository repository;
    private final ProjectAccess access;
    private final EventStreamHub hub;

    public EventQueryService(
        EventLogRepository repository,
        ProjectAccess access,
        EventStreamHub hub
    ) {
        this.repository = repository;
        this.access = access;
        this.hub = hub;
    }

    /**
     * One page in ascending sequence order. With {@code after}: the events following it (catch-up). With
     * {@code before}: the events preceding it (scroll back). With neither: the newest events.
     */
    @Transactional(readOnly = true)
    public ProjectEvent.Page history(
        UUID projectId,
        Long after,
        Long before,
        Filter filter,
        Integer limit
    ) {
        access.require(projectId, Permission.PROJECT_READ);
        int n = limit == null || limit < 1 ? 100 : Math.min(limit, MAX_PAGE);
        long latest = repository.latestSequence(projectId);
        List<ProjectEvent> rows;
        if (after != null) {
            rows = repository.findAfter(projectId, after, filter, n + 1);
            boolean more = rows.size() > n;
            return new ProjectEvent.Page(
                more ? rows.subList(0, n) : rows,
                latest,
                more
            );
        }
        long upper = before != null ? before : latest + 1;
        rows = new ArrayList<>(
            repository.findBefore(projectId, upper, filter, n + 1)
        );
        boolean more = rows.size() > n;
        if (more) {
            rows = rows.subList(0, n);
        }
        Collections.reverse(rows);
        return new ProjectEvent.Page(List.copyOf(rows), latest, more);
    }

    /**
     * System read for internal consumers (notifications): events after a sequence, ascending, without an access
     * check. Never expose this through a web endpoint.
     */
    @Transactional(readOnly = true)
    public List<ProjectEvent> systemAfter(
        UUID projectId,
        long after,
        int limit
    ) {
        return repository.findAfter(
            projectId,
            after,
            EventLogRepository.Filter.none(),
            Math.max(1, Math.min(limit, MAX_PAGE))
        );
    }

    /** Whether a job already recorded an event of this type; system use (no access check). */
    @Transactional(readOnly = true)
    public boolean systemJobHasEvent(
        UUID projectId,
        UUID jobId,
        String eventType
    ) {
        return repository.jobHasEvent(projectId, jobId, eventType);
    }

    /** Latest sequence number of a project's log (0 when empty); system use. */
    @Transactional(readOnly = true)
    public long systemLatestSequence(UUID projectId) {
        return repository.latestSequence(projectId);
    }

    /** Streams up to {@value #MAX_EXPORT} matching events, oldest first, to the sink (NDJSON download). */
    @Transactional(readOnly = true)
    public void export(
        UUID projectId,
        Filter filter,
        Runnable authorized,
        Consumer<ProjectEvent> sink
    ) {
        access.require(projectId, Permission.PROJECT_READ);
        authorized.run();
        long cursor = 0;
        int sent = 0;
        while (sent < MAX_EXPORT) {
            List<ProjectEvent> chunk = repository.findAfter(
                projectId,
                cursor,
                filter,
                Math.min(EXPORT_CHUNK, MAX_EXPORT - sent)
            );
            for (ProjectEvent e : chunk) {
                sink.accept(e);
            }
            sent += chunk.size();
            if (chunk.size() < EXPORT_CHUNK) {
                return;
            }
            cursor = chunk.get(chunk.size() - 1).sequenceNumber();
        }
    }

    /**
     * Most recent events (INFO and above) across the given projects, newest first. The caller must already have
     * limited {@code projectIds} to projects the user may read (e.g. through ProjectAccess.readableProjects()).
     */
    @Transactional(readOnly = true)
    public List<ProjectEvent> recentAcross(
        java.util.Collection<UUID> projectIds,
        int limit
    ) {
        return repository.recent(
            projectIds,
            false,
            EventSeverity.INFO,
            Math.min(Math.max(limit, 1), 50)
        );
    }

    /** Opens a live stream for the current user (resuming after {@code after} when given). */
    public SseEmitter stream(
        UUID projectId,
        Long after,
        EventStreamHub.StreamFilter filter
    ) {
        QaiPrincipal principal = access.require(
            projectId,
            Permission.PROJECT_READ
        );
        return hub.subscribe(
            projectId,
            principal.userId(),
            principal.sessionId(),
            after,
            filter
        );
    }
}
