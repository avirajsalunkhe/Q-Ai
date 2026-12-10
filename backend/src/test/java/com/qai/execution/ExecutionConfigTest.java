package com.qai.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.qai.common.error.QaiException;
import com.qai.execution.ExecutionLimitsService.Limits;
import com.qai.execution.ExecutionStore.BrowserTarget;
import com.qai.execution.ExecutionStore.Config;
import com.qai.projects.ProjectPolicies.ExecutionPolicy;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Run configuration: defaults, administrator limits and project policy are enforced before anything is queued. */
class ExecutionConfigTest {

    private static final Limits LIMITS = ExecutionLimitsService.DEFAULTS;
    private static final ExecutionPolicy POLICY = ExecutionPolicy.DEFAULT;

    private static Config config(
        List<BrowserTarget> browsers,
        Integer workers,
        Integer shards,
        Integer retries,
        Boolean headless,
        String video,
        String failureBehavior
    ) {
        return new Config(
            browsers,
            workers,
            shards,
            retries,
            null,
            null,
            headless,
            null,
            video,
            null,
            failureBehavior,
            null,
            null,
            null,
            null
        );
    }

    @Test
    void appliesSafeDefaults() {
        Config c = ExecutionService.resolveConfig(null, LIMITS, POLICY);
        assertThat(c.browsers()).containsExactly(
            new BrowserTarget("CHROMIUM", "DESKTOP")
        );
        assertThat(c.workers()).isEqualTo(2);
        assertThat(c.shards()).isEqualTo(1);
        assertThat(c.retries()).isZero();
        assertThat(c.testTimeoutMs()).isEqualTo(30_000);
        // The project policy (60 min) caps the administrator limit (120 min).
        assertThat(c.runTimeoutMinutes()).isEqualTo(60);
        assertThat(c.headless()).isTrue();
        assertThat(c.video()).isEqualTo("OFF");
        assertThat(c.failureBehavior()).isEqualTo("CONTINUE");
        assertThat(c.maxFailures()).isNull();
        assertThat(c.includeMutations()).isFalse();
    }

    @Test
    void deduplicatesTargetsAndStopsAfterOneFailureByDefault() {
        BrowserTarget wk = new BrowserTarget("WEBKIT", "MOBILE");
        Config c = ExecutionService.resolveConfig(
            config(
                List.of(wk, wk),
                null,
                null,
                null,
                null,
                null,
                "STOP_AFTER_FAILURES"
            ),
            LIMITS,
            POLICY
        );
        assertThat(c.browsers()).containsExactly(wk);
        assertThat(c.maxFailures()).isEqualTo(1);
    }

    @Test
    void rejectsValuesBeyondTheAdministratorLimits() {
        assertThatThrownBy(() ->
            ExecutionService.resolveConfig(
                config(null, 5, null, null, null, null, null),
                LIMITS,
                POLICY
            )
        )
            .isInstanceOf(QaiException.class)
            .hasMessageContaining("workers must be between 1 and 4");
        assertThatThrownBy(() ->
            ExecutionService.resolveConfig(
                config(null, null, 0, null, null, null, null),
                LIMITS,
                POLICY
            )
        ).hasMessageContaining("shards");
        assertThatThrownBy(() ->
            ExecutionService.resolveConfig(
                config(null, null, null, 3, null, null, null),
                LIMITS,
                POLICY
            )
        ).hasMessageContaining("retries");
        assertThatThrownBy(() ->
            ExecutionService.resolveConfig(
                config(null, null, null, null, false, null, null),
                LIMITS,
                POLICY
            )
        ).hasMessageContaining("Headed runs");
        assertThatThrownBy(() ->
            ExecutionService.resolveConfig(
                config(
                    List.of(new BrowserTarget("SAFARI", "DESKTOP")),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null
                ),
                LIMITS,
                POLICY
            )
        ).hasMessageContaining("Unknown engine");
        assertThatThrownBy(() ->
            ExecutionService.resolveConfig(
                config(null, null, null, null, null, null, "SOMETIMES"),
                LIMITS,
                POLICY
            )
        ).hasMessageContaining("failureBehavior");
    }

    @Test
    void honoursEngineAndVideoRestrictions() {
        Limits strict = new Limits(
            4,
            4,
            2,
            120_000,
            120,
            10,
            List.of("CHROMIUM"),
            false,
            false,
            "PROCESS",
            2.0,
            4096,
            30,
            null
        );
        assertThatThrownBy(() ->
            ExecutionService.resolveConfig(
                config(
                    List.of(new BrowserTarget("FIREFOX", "DESKTOP")),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null
                ),
                strict,
                POLICY
            )
        ).hasMessageContaining("does not allow FIREFOX");
        assertThatThrownBy(() ->
            ExecutionService.resolveConfig(
                config(null, null, null, null, null, "ON", null),
                strict,
                POLICY
            )
        ).hasMessageContaining("Video recording");
    }
}
