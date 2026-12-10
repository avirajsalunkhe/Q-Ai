package com.qai.contracts;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.qai.common.error.ErrorCode;
import com.qai.common.web.ApiError;
import com.qai.common.web.ApiErrors;
import com.qai.events.StreamNames;
import com.qai.orchestration.api.ErrorInfo;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import com.qai.orchestration.api.WorkerProtocol;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Java-produced JSON must satisfy the shared JSON Schemas; Java constants must match the shared data files. */
class JavaContractConformanceTest {

    private static final UUID ID = UUID.fromString(
        "01936b1e-7a3c-7cc2-9b1e-0123456789ab"
    );
    private static final Instant NOW = Instant.parse(
        "2026-12-10T10:15:30.123456Z"
    );

    @Test
    void jobViewMatchesJobSchema() {
        JobView running = new JobView(
            ID,
            null,
            "system.echo",
            "automation",
            JobState.RUNNING,
            5,
            1,
            3,
            "key-1",
            "corr-12345678",
            Map.of("hello", "world"),
            null,
            null,
            Map.of("phase", "waiting"),
            null,
            "worker-1",
            NOW.plusSeconds(60),
            false,
            false,
            NOW,
            null,
            NOW,
            NOW,
            NOW,
            null
        );
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("job.schema.json"),
                running
            )
        ).isEmpty();

        JobView failed = new JobView(
            ID,
            ID,
            "system.echo",
            "ai",
            JobState.FAILED,
            9,
            3,
            3,
            null,
            "corr-12345678",
            Map.of(),
            null,
            null,
            null,
            ErrorInfo.of("HANDLER_ERROR", "boom", true),
            null,
            null,
            false,
            false,
            NOW,
            NOW,
            NOW,
            NOW,
            NOW,
            NOW
        );
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("job.schema.json"),
                failed
            )
        ).isEmpty();
    }

    @Test
    void jobSchemaRejectsAnInvalidState() {
        JsonNode node = ContractSchemas.MAPPER.valueToTree(
            new JobView(
                ID,
                null,
                "system.echo",
                "ai",
                JobState.QUEUED,
                5,
                0,
                3,
                null,
                "corr-12345678",
                Map.of(),
                null,
                null,
                null,
                null,
                null,
                null,
                false,
                false,
                NOW,
                null,
                NOW,
                NOW,
                null,
                null
            )
        );
        ((com.fasterxml.jackson.databind.node.ObjectNode) node).put(
            "state",
            "DONE"
        );
        assertThat(
            ContractSchemas.schema("job.schema.json").validate(node)
        ).isNotEmpty();
    }

    @Test
    void heartbeatResponseMatchesWorkerProtocol() {
        var response = new WorkerProtocol.HeartbeatResponse(
            ID,
            JobState.CANCELLING,
            NOW,
            true,
            false
        );
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema(
                    "worker-protocol.schema.json",
                    "HeartbeatResponse"
                ),
                response
            )
        ).isEmpty();
    }

    @Test
    void apiErrorMatchesApiErrorSchema() {
        ApiError error = ApiErrors.of(
            ErrorCode.VALIDATION_FAILED,
            "bad",
            "/internal/v1/jobs",
            List.of(new ApiError.FieldError("type", "must match"))
        );
        assertThat(
            ContractSchemas.validate(
                ContractSchemas.schema("api-error.schema.json"),
                error
            )
        ).isEmpty();
    }

    @Test
    void workerRequestExamplesDeserializeIntoJavaRecords() throws Exception {
        String complete = """
        {"workerId":"automation-engine-host-1","outcome":"FAILED",
         "error":{"code":"UPSTREAM_TIMEOUT","message":"slow","retryable":true}}""";
        JsonNode node = ContractSchemas.MAPPER.readTree(complete);
        assertThat(
            ContractSchemas.schema(
                "worker-protocol.schema.json",
                "CompleteRequest"
            ).validate(node)
        ).isEmpty();
        var request = ContractSchemas.MAPPER.treeToValue(
            node,
            WorkerProtocol.CompleteRequest.class
        );
        assertThat(request.error().retryable()).isTrue();
    }

    @Test
    void javaJobStateMachineMatchesJobStatesJson() {
        JsonNode doc = ContractSchemas.readData("job-states.json");
        Set<String> states = new HashSet<>();
        doc.get("states").forEach(s -> states.add(s.asText()));
        assertThat(states).containsExactlyInAnyOrderElementsOf(
            EnumSet.allOf(JobState.class).stream().map(Enum::name).toList()
        );

        for (JobState from : JobState.values()) {
            List<String> expected = new ArrayList<>();
            doc.get("transitions")
                .get(from.name())
                .forEach(t -> expected.add(t.asText()));
            assertThat(
                from.allowedTransitions().stream().map(Enum::name).toList()
            )
                .as("transitions from %s", from)
                .containsExactlyInAnyOrderElementsOf(expected);
        }
        Set<String> terminal = new HashSet<>();
        doc.get("terminal").forEach(t -> terminal.add(t.asText()));
        for (JobState s : JobState.values()) {
            assertThat(s.isTerminal())
                .as("%s terminal", s)
                .isEqualTo(terminal.contains(s.name()));
        }
    }

    @Test
    void javaStreamNamesMatchStreamsJson() {
        JsonNode doc = ContractSchemas.readData("streams.json");
        assertThat(doc.get("eventStream").asText()).isEqualTo(
            StreamNames.EVENT_STREAM
        );
        assertThat(doc.get("deadLetterStream").asText()).isEqualTo(
            StreamNames.DEAD_LETTER_STREAM
        );
        assertThat(doc.get("messageField").asText()).isEqualTo(
            StreamNames.MESSAGE_FIELD
        );
        Set<String> queues = new HashSet<>();
        doc.get("queues").fieldNames().forEachRemaining(queues::add);
        assertThat(queues).containsExactlyInAnyOrderElementsOf(
            StreamNames.QUEUE_STREAMS.keySet()
        );
        for (String q : queues) {
            assertThat(StreamNames.QUEUE_STREAMS.get(q)).isEqualTo(
                doc.get("queues").get(q).get("stream").asText()
            );
            assertThat(StreamNames.QUEUE_GROUPS.get(q)).isEqualTo(
                doc.get("queues").get(q).get("consumerGroup").asText()
            );
        }
    }

    @Test
    void errorCodesMatchTheContractPattern() {
        for (ErrorCode code : ErrorCode.values()) {
            assertThat(code.name()).matches("^[A-Z][A-Z0-9_]{2,63}$");
        }
    }
}
