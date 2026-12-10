package com.qai.events;

import com.qai.common.ids.Ids;
import com.qai.common.web.CorrelationId;
import com.qai.events.domain.EventLogRepository;
import com.qai.events.internal.EventNotifier;
import java.time.Clock;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * The central, project-scoped event log behind Live Logs, recent activity and the event stream.
 *
 * <p>{@link #append} joins the caller's transaction, so an event is stored if and only if the change it describes
 * commits. The per-project sequence row stays locked until that commit: call {@code append} as late as possible in
 * the transaction to keep the lock short. After commit, open streams are woken (in-process and through Redis
 * pub/sub for other instances); streams also poll, so a lost notification only delays delivery.
 */
@Service
public class ProjectEventLog {

    private final EventLogRepository repository;
    private final EventNotifier notifier;
    private final Clock clock;

    public ProjectEventLog(
        EventLogRepository repository,
        EventNotifier notifier,
        Clock clock
    ) {
        this.repository = repository;
        this.notifier = notifier;
        this.clock = clock;
    }

    @Transactional(propagation = Propagation.REQUIRED)
    public ProjectEvent append(EventDraft draft) {
        return append(draft, CorrelationId.current());
    }

    /** As {@link #append(EventDraft)} with an explicit correlation id (e.g. a worker request's). */
    @Transactional(propagation = Propagation.REQUIRED)
    public ProjectEvent append(EventDraft draft, String correlationId) {
        long sequence = repository.allocateSequence(draft.projectId());
        ProjectEvent event = new ProjectEvent(
            Ids.newId(),
            draft.eventType(),
            clock.instant(),
            draft.projectId(),
            draft.jobId(),
            draft.runId(),
            correlationId,
            limit(draft.agentId(), 100),
            limit(draft.moduleName(), 200),
            draft.stage(),
            draft.severity(),
            EventSanitizer.message(draft.message()),
            EventSanitizer.metadata(draft.metadata()),
            draft.progressPercent(),
            sequence
        );
        repository.insert(event);
        notifyAfterCommit(draft.projectId(), sequence);
        return event;
    }

    private void notifyAfterCommit(UUID projectId, long sequence) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            notifier.committed(projectId, sequence);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(
            new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    notifier.committed(projectId, sequence);
                }
            }
        );
    }

    private static String limit(String s, int max) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = EventSanitizer.message(s);
        return t.length() <= max ? t : t.substring(0, max);
    }
}
