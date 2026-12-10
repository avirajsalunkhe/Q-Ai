package com.qai.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Cron handling: 5- and 6-field expressions, IANA time zones, DST-aware next occurrences. */
class ScheduleCronTest {

    @Test
    void normalizesFiveFieldCron() {
        assertThat(ScheduleService.normalizeCron("  0   2 * * 1-5 ")).isEqualTo(
            "0 0 2 * * 1-5"
        );
        assertThat(ScheduleService.normalizeCron("30 0 2 * * *")).isEqualTo(
            "30 0 2 * * *"
        );
    }

    @Test
    void rejectsInvalidCron() {
        assertThatThrownBy(() ->
            ScheduleService.normalizeCron("every day")
        ).hasMessageContaining("Invalid cron");
        assertThatThrownBy(() ->
            ScheduleService.normalizeCron(" ")
        ).hasMessageContaining("required");
    }

    @Test
    void computesNextOccurrenceInTheScheduleTimeZone() {
        Instant after = Instant.parse("2026-12-11T00:00:00Z");
        // 02:00 in Kolkata (UTC+5:30) is 20:30 UTC the previous day; next one after midnight UTC is 20:30 on the 11th.
        assertThat(
            ScheduleService.next("0 0 2 * * *", "Asia/Kolkata", after)
        ).isEqualTo(Instant.parse("2026-12-11T20:30:00Z"));
        // New York switches to daylight time on 2027-03-14: 02:30 does not exist that day, the next run is the 15th.
        assertThat(
            ScheduleService.next(
                "0 30 2 * * *",
                "America/New_York",
                Instant.parse("2027-03-14T05:00:00Z")
            )
        ).isEqualTo(Instant.parse("2027-03-15T06:30:00Z"));
    }

    @Test
    void anOccurrenceIsMissedOnlyAfterTheGracePeriod() {
        Instant at = Instant.parse("2026-12-11T10:00:00Z");
        assertThat(ScheduleService.missed(at, at)).isFalse();
        assertThat(
            ScheduleService.missed(at, at.plus(ScheduleService.MISSED_GRACE))
        ).isFalse();
        assertThat(
            ScheduleService.missed(
                at,
                at.plus(ScheduleService.MISSED_GRACE).plusSeconds(1)
            )
        ).isTrue();
    }
}
