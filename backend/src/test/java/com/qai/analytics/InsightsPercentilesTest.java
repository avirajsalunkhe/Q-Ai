package com.qai.analytics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Nearest-rank percentiles and rates used by the insights endpoint. */
class InsightsPercentilesTest {

    @Test
    void nearestRankPercentiles() {
        List<Long> values = new ArrayList<>();
        for (long i = 100; i >= 1; i--) values.add(i);
        InsightsService.Percentiles p = InsightsService.of(values, 1000);
        assertThat(p.p50()).isEqualTo(50L);
        assertThat(p.p95()).isEqualTo(95L);
        assertThat(p.max()).isEqualTo(100L);
        assertThat(p.samples()).isEqualTo(100);
        assertThat(p.sampled()).isFalse();
    }

    @Test
    void emptyNullsAndSampling() {
        assertThat(InsightsService.of(List.of(), 10).p50()).isNull();
        InsightsService.Percentiles one = InsightsService.of(Arrays.asList(7L, null), 10);
        assertThat(one.p50()).isEqualTo(7L);
        assertThat(one.p95()).isEqualTo(7L);
        assertThat(one.samples()).isEqualTo(1);
        assertThat(InsightsService.of(List.of(1L, 2L), 2).sampled()).isTrue();
    }

    @Test
    void ratesAreRoundedAndUndefinedWithoutData() {
        assertThat(InsightsService.rate(1, 3)).isEqualTo(33.33);
        assertThat(InsightsService.rate(0, 0)).isNull();
    }
}
