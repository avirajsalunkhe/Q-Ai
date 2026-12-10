package com.qai.orchestration.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.qai.common.error.InvalidStateTransitionException;
import com.qai.orchestration.api.ErrorInfo;
import com.qai.orchestration.api.JobState;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JobEntityTest {

    private final Instant t0 = Instant.parse("2026-12-10T10:00:00Z");

    private JobEntity newJob() {
        return JobEntity.queued(
            UUID.randomUUID(),
            null,
            "system.echo",
            "ai",
            5,
            2,
            null,
            "corr-12345678",
            Map.of(),
            t0
        );
    }

    @Test
    void leaseStartsAnAttemptAndRecordsTheOwner() {
        JobEntity job = newJob();
        job.startAttempt("worker-1", t0, t0.plusSeconds(60));
        assertThat(job.getState()).isEqualTo(JobState.RUNNING);
        assertThat(job.getAttempt()).isEqualTo(1);
        assertThat(job.isLeasedBy("worker-1")).isTrue();
        assertThat(job.isLeasedBy("worker-2")).isFalse();
        assertThat(job.getStartedAt()).isEqualTo(t0);
    }

    @Test
    void retryReleasesTheLeaseAndSchedulesTheNextAttempt() {
        JobEntity job = newJob();
        job.startAttempt("worker-1", t0, t0.plusSeconds(60));
        job.requeueForRetry(
            ErrorInfo.of("TIMEOUT", "slow", true),
            t0.plusSeconds(30),
            t0.plusSeconds(1)
        );
        assertThat(job.getState()).isEqualTo(JobState.QUEUED);
        assertThat(job.getLeaseOwner()).isNull();
        assertThat(job.getNextAttemptAt()).isEqualTo(t0.plusSeconds(30));
        assertThat(job.hasAttemptsLeft()).isTrue();
    }

    @Test
    void terminalStatesAreFinal() {
        JobEntity job = newJob();
        job.startAttempt("worker-1", t0, t0.plusSeconds(60));
        job.finish(
            JobState.SUCCEEDED,
            Map.of("ok", true),
            null,
            t0.plusSeconds(5)
        );
        assertThat(job.getFinishedAt()).isEqualTo(t0.plusSeconds(5));
        assertThatThrownBy(() ->
            job.startAttempt("worker-2", t0, t0)
        ).isInstanceOf(InvalidStateTransitionException.class);
        assertThatThrownBy(() -> job.requestCancel(t0)).isInstanceOf(
            InvalidStateTransitionException.class
        );
        assertThatThrownBy(() -> job.resume(t0)).isInstanceOf(
            InvalidStateTransitionException.class
        );
    }

    @Test
    void queuedJobsCannotFinishWithoutRunning() {
        JobEntity job = newJob();
        assertThatThrownBy(() ->
            job.finish(JobState.SUCCEEDED, null, null, t0)
        ).isInstanceOf(InvalidStateTransitionException.class);
        assertThatThrownBy(() ->
            job.finish(JobState.RUNNING, null, null, t0)
        ).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cancellationOfARunningJobGoesThroughCancelling() {
        JobEntity job = newJob();
        job.startAttempt("worker-1", t0, t0.plusSeconds(60));
        job.requestCancel(t0);
        assertThat(job.getState()).isEqualTo(JobState.CANCELLING);
        assertThat(job.isCancelRequested()).isTrue();
        assertThat(job.isLeasedBy("worker-1"))
            .as("worker keeps the lease until it acknowledges")
            .isTrue();
        job.finish(JobState.CANCELLED, null, null, t0);
        assertThat(job.getLeaseOwner()).isNull();
    }

    @Test
    void pauseKeepsTheCheckpointAndResumeRequeues() {
        JobEntity job = newJob();
        job.startAttempt("worker-1", t0, t0.plusSeconds(60));
        job.requestPause(t0);
        assertThat(job.isPauseRequested()).isTrue();
        job.pause(Map.of("page", 3), t0.plusSeconds(2));
        assertThat(job.getState()).isEqualTo(JobState.PAUSED);
        assertThat(job.getCheckpoint()).containsEntry("page", 3);
        assertThat(job.isPauseRequested()).isFalse();
        job.resume(t0.plusSeconds(10));
        assertThat(job.getState()).isEqualTo(JobState.QUEUED);
        assertThat(job.getNextAttemptAt()).isEqualTo(t0.plusSeconds(10));
    }
}
