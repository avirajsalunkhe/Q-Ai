package com.qai.events;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.SessionGuard;
import com.qai.events.domain.EventLogRepository;
import com.qai.events.internal.EventNotifier;
import com.qai.events.internal.EventStreamProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Delivers project events to open SSE streams in sequence order.
 *
 * <p>Each stream tracks the last sequence number it was sent. A single delivery thread reads new events from MySQL
 * (authoritative) and sends each stream the events above its cursor, so every stream sees events exactly once, in
 * order, without gaps, whatever order notifications arrive in. Delivery is triggered by commit notifications (local
 * or Redis pub/sub) and by a fallback poll. The SSE id is the sequence number: a reconnecting client sends it back
 * as Last-Event-ID and resumes where it stopped (up to {@code maxReplay} events; older gaps are announced with a
 * {@code gap} event and must be read through the history API).
 *
 * <p>Access is re-validated periodically: a revoked session, a removed membership or a lost permission ends the
 * stream with a {@code revoked} event.
 */
@Component
public class EventStreamHub {

    public static final String EVENT = "platform-event";
    private static final Logger log = LoggerFactory.getLogger(
        EventStreamHub.class
    );
    private static final int MAX_ROUNDS = 20;

    private final EventLogRepository repository;
    private final ProjectAccess access;
    private final SessionGuard sessions;
    private final EventStreamProperties properties;
    private final Clock clock;
    private final Map<UUID, Set<Stream>> byProject = new ConcurrentHashMap<>();
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService executor =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "qai-event-stream");
            t.setDaemon(true);
            return t;
        });

    /** Optional server-side narrowing of one stream. */
    public record StreamFilter(UUID jobId, UUID runId) {
        boolean matches(ProjectEvent e) {
            return (
                (jobId == null || jobId.equals(e.jobId())) &&
                (runId == null || runId.equals(e.runId()))
            );
        }
    }

    private static final class Stream {

        final UUID projectId;
        final UUID userId;
        final UUID sessionId;
        final StreamFilter filter;
        final SseEmitter emitter;
        final AtomicBoolean closed = new AtomicBoolean();
        volatile long cursor;
        volatile Instant checkedAt;

        Stream(
            UUID projectId,
            UUID userId,
            UUID sessionId,
            StreamFilter filter,
            SseEmitter emitter,
            long cursor,
            Instant now
        ) {
            this.projectId = projectId;
            this.userId = userId;
            this.sessionId = sessionId;
            this.filter = filter;
            this.emitter = emitter;
            this.cursor = cursor;
            this.checkedAt = now;
        }
    }

    public EventStreamHub(
        EventLogRepository repository,
        ProjectAccess access,
        SessionGuard sessions,
        EventNotifier notifier,
        EventStreamProperties properties,
        Clock clock
    ) {
        this.repository = repository;
        this.access = access;
        this.sessions = sessions;
        this.properties = properties;
        this.clock = clock;
        notifier.addListener(this::wake);
    }

    @PostConstruct
    void start() {
        long poll = properties.pollInterval().toMillis();
        executor.scheduleWithFixedDelay(
            this::pollAll,
            poll,
            poll,
            TimeUnit.MILLISECONDS
        );
        long hb = properties.heartbeatInterval().toMillis();
        executor.scheduleWithFixedDelay(
            this::heartbeatAll,
            hb,
            hb,
            TimeUnit.MILLISECONDS
        );
        long check = properties.accessRecheckInterval().toMillis();
        executor.scheduleWithFixedDelay(
            this::recheckAccess,
            check,
            check,
            TimeUnit.MILLISECONDS
        );
    }

    @PreDestroy
    void stop() {
        executor.shutdownNow();
        byProject
            .values()
            .forEach(streams -> streams.forEach(s -> close(s, null)));
    }

    /**
     * Opens a stream. The caller has already checked that the user may read the project. {@code after} is the last
     * sequence the client has (Last-Event-ID or ?after=); null = start with live events only.
     */
    public SseEmitter subscribe(
        UUID projectId,
        UUID userId,
        UUID sessionId,
        Long after,
        StreamFilter filter
    ) {
        int total = byProject.values().stream().mapToInt(Set::size).sum();
        if (total >= properties.maxStreams()) {
            throw new QaiException(
                ErrorCode.SERVICE_UNAVAILABLE,
                "Too many event streams; retry later"
            );
        }
        long mine = byProject
            .values()
            .stream()
            .flatMap(Set::stream)
            .filter(s -> s.userId.equals(userId))
            .count();
        if (mine >= properties.maxStreamsPerUser()) {
            throw new QaiException(
                ErrorCode.TOO_MANY_REQUESTS,
                "Too many open event streams for this user"
            );
        }
        long latest = repository.latestSequence(projectId);
        long start =
            after == null ? latest : Math.max(0, Math.min(after, latest));
        SseEmitter emitter = new SseEmitter(
            properties.streamTimeout().toMillis()
        );
        Stream stream = new Stream(
            projectId,
            userId,
            sessionId,
            filter,
            emitter,
            start,
            clock.instant()
        );
        if (latest - start > properties.maxReplay()) {
            long resume = latest - properties.maxReplay();
            send(
                stream,
                SseEmitter.event()
                    .name("gap")
                    .data(
                        Map.of("fromSequence", start, "resumeSequence", resume),
                        MediaType.APPLICATION_JSON
                    )
            );
            stream.cursor = resume;
        }
        send(
            stream,
            SseEmitter.event()
                .name("ready")
                .reconnectTime(3_000)
                .data(
                    Map.of(
                        "latestSequence",
                        latest,
                        "resumeFrom",
                        stream.cursor
                    ),
                    MediaType.APPLICATION_JSON
                )
        );
        emitter.onCompletion(() -> remove(stream));
        emitter.onTimeout(() -> remove(stream));
        emitter.onError(e -> remove(stream));
        byProject.compute(projectId, (k, v) -> {
            Set<Stream> set = v == null ? new CopyOnWriteArraySet<>() : v;
            set.add(stream);
            return set;
        });
        wake(projectId);
        return emitter;
    }

    public int openStreams() {
        return byProject.values().stream().mapToInt(Set::size).sum();
    }

    /** Schedules a delivery round for a project (coalesced). */
    void wake(UUID projectId) {
        if (!byProject.containsKey(projectId) || !pending.add(projectId)) {
            return;
        }
        try {
            executor.execute(() -> {
                pending.remove(projectId);
                deliver(projectId);
            });
        } catch (RejectedExecutionException e) {
            pending.remove(projectId);
        }
    }

    private void pollAll() {
        byProject.keySet().forEach(this::wake);
    }

    private void deliver(UUID projectId) {
        try {
            for (int round = 0; round < MAX_ROUNDS; round++) {
                Set<Stream> streams = byProject.get(projectId);
                if (streams == null || streams.isEmpty()) {
                    return;
                }
                long from = streams
                    .stream()
                    .mapToLong(s -> s.cursor)
                    .min()
                    .orElse(0);
                List<ProjectEvent> batch = repository.findAfter(
                    projectId,
                    from,
                    EventLogRepository.Filter.none(),
                    properties.batchSize()
                );
                if (batch.isEmpty()) {
                    return;
                }
                long last = batch.get(batch.size() - 1).sequenceNumber();
                for (Stream s : streams) {
                    for (ProjectEvent e : batch) {
                        if (
                            e.sequenceNumber() > s.cursor &&
                            s.filter.matches(e) &&
                            !s.closed.get()
                        ) {
                            send(
                                s,
                                SseEmitter.event()
                                    .id(Long.toString(e.sequenceNumber()))
                                    .name(EVENT)
                                    .data(e, MediaType.APPLICATION_JSON)
                            );
                        }
                    }
                    if (s.cursor < last) {
                        s.cursor = last;
                    }
                }
                if (batch.size() < properties.batchSize()) {
                    return;
                }
            }
            wake(projectId);
        } catch (RuntimeException e) {
            log.warn(
                "Event delivery for project {} failed; retrying on next poll: {}",
                projectId,
                e.getMessage()
            );
        }
    }

    private void heartbeatAll() {
        byProject
            .values()
            .forEach(streams ->
                streams.forEach(s -> send(s, SseEmitter.event().comment("hb")))
            );
    }

    private void recheckAccess() {
        Instant now = clock.instant();
        Instant due = now.minus(properties.accessRecheckInterval());
        for (Set<Stream> streams : byProject.values()) {
            for (Stream s : streams) {
                if (s.checkedAt.isAfter(due)) {
                    continue;
                }
                try {
                    boolean ok =
                        sessions.isActive(s.sessionId, s.userId) &&
                        access.isAllowed(
                            s.userId,
                            s.projectId,
                            Permission.PROJECT_READ
                        );
                    s.checkedAt = now;
                    if (!ok) {
                        log.info(
                            "Closing event stream: access revoked (user={}, project={})",
                            s.userId,
                            s.projectId
                        );
                        close(
                            s,
                            SseEmitter.event()
                                .name("revoked")
                                .data(
                                    Map.of("reason", "access_revoked"),
                                    MediaType.APPLICATION_JSON
                                )
                        );
                    }
                } catch (RuntimeException e) {
                    log.warn(
                        "Access re-check failed; will retry: {}",
                        e.getMessage()
                    );
                }
            }
        }
    }

    private void send(Stream s, SseEmitter.SseEventBuilder event) {
        if (s.closed.get()) {
            return;
        }
        try {
            s.emitter.send(event);
        } catch (IOException | IllegalStateException e) {
            log.debug("Dropping event stream: {}", e.getMessage());
            remove(s);
        }
    }

    private void close(Stream s, SseEmitter.SseEventBuilder last) {
        if (last != null) {
            send(s, last);
        }
        remove(s);
        try {
            s.emitter.complete();
        } catch (IllegalStateException e) {
            log.debug("Event stream already completed: {}", e.getMessage());
        }
    }

    private void remove(Stream s) {
        s.closed.set(true);
        byProject.computeIfPresent(s.projectId, (k, v) -> {
            v.remove(s);
            return v.isEmpty() ? null : v;
        });
    }
}
