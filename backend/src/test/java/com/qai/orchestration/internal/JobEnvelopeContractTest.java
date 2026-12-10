package com.qai.orchestration.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.qai.contracts.ContractSchemas;
import com.qai.orchestration.domain.JobEntity;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class JobEnvelopeContractTest {

    @Test
    void dispatchEnvelopeMatchesJobEnvelopeSchema() {
        Instant now = Instant.parse("2026-12-10T10:15:30.123456Z");
        JobEntity job = JobEntity.queued(
            UUID.fromString("01936b1e-7a3c-7cc2-9b1e-0123456789ab"),
            UUID.fromString("01936b1e-7a3c-7cc2-9b1e-0123456789ac"),
            "automation.browser-check",
            "automation",
            5,
            3,
            null,
            "qai-01936b1e-7a3c-7cc2-9b1e-0123456789ad",
            Map.of(),
            now
        );
        Map<String, Object> envelope = JobDispatcher.envelope(
            job,
            UUID.fromString("01936b1e-7a3c-7cc2-9b1e-0123456789ae"),
            now
        );
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("job-envelope.schema.json"),
                envelope
            )
        ).isEmpty();
    }
}
