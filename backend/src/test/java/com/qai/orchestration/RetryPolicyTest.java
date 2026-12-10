package com.qai.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RetryPolicyTest {

    private final RetryPolicy lowest = new RetryPolicy(
        Duration.ofSeconds(5),
        Duration.ofMinutes(10),
        () -> 0.0
    );
    private final RetryPolicy highest = new RetryPolicy(
        Duration.ofSeconds(5),
        Duration.ofMinutes(10),
        () -> 1.0
    );

    @Test
    void doublesPerAttemptWithinTheJitterBand() {
        assertThat(lowest.delayAfter(1)).isEqualTo(Duration.ofMillis(2_500));
        assertThat(highest.delayAfter(1)).isEqualTo(Duration.ofSeconds(5));
        assertThat(lowest.delayAfter(2)).isEqualTo(Duration.ofSeconds(5));
        assertThat(highest.delayAfter(3)).isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void isCappedAtMax() {
        assertThat(highest.delayAfter(30)).isEqualTo(Duration.ofMinutes(10));
        assertThat(highest.delayAfter(Integer.MAX_VALUE)).isEqualTo(
            Duration.ofMinutes(10)
        );
        assertThat(lowest.delayAfter(30)).isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void treatsNonPositiveAttemptsAsFirst() {
        assertThat(highest.delayAfter(0)).isEqualTo(Duration.ofSeconds(5));
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() ->
            new RetryPolicy(Duration.ZERO, Duration.ofSeconds(1), () -> 0.5)
        ).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() ->
            new RetryPolicy(
                Duration.ofSeconds(2),
                Duration.ofSeconds(1),
                () -> 0.5
            )
        ).isInstanceOf(IllegalArgumentException.class);
    }
}
