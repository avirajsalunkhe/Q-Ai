package com.qai.events.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.events.EventQueryService;
import com.qai.events.EventSeverity;
import com.qai.events.EventStage;
import com.qai.events.EventStreamHub;
import com.qai.events.ProjectEvent;
import com.qai.events.domain.EventLogRepository.Filter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@Validated
@Tag(name = "Events")
@SecurityRequirement(name = "bearer")
public class EventController {

    private final EventQueryService events;
    private final ObjectMapper json;

    public EventController(EventQueryService events, ObjectMapper json) {
        this.events = events;
        this.json = json;
    }

    @GetMapping("/api/v1/projects/{projectId}/events")
    @Operation(
        summary = "Event history in sequence order (after = catch up, before = scroll back, neither = newest)"
    )
    public ProjectEvent.Page history(
        @PathVariable UUID projectId,
        @RequestParam(required = false) @Min(0) Long after,
        @RequestParam(required = false) @Min(1) Long before,
        @RequestParam(required = false) UUID jobId,
        @RequestParam(required = false) UUID runId,
        @RequestParam(required = false) EventStage stage,
        @RequestParam(required = false) EventSeverity minSeverity,
        @RequestParam(required = false) @Size(max = 100) String agentId,
        @RequestParam(required = false) @Size(max = 200) String q,
        @RequestParam(required = false) Integer limit
    ) {
        if (after != null && before != null) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Use either after or before, not both"
            );
        }
        return events.history(
            projectId,
            after,
            before,
            filter(jobId, runId, stage, minSeverity, agentId, q),
            limit
        );
    }

    @GetMapping(
        value = "/api/v1/projects/{projectId}/events/stream",
        produces = MediaType.TEXT_EVENT_STREAM_VALUE
    )
    @Operation(
        summary = "Live event stream (SSE). Resume with the Last-Event-ID header or ?after=<sequence>. " +
            "Events: ready, platform-event (id = sequenceNumber), gap, revoked; comments are heartbeats."
    )
    public SseEmitter stream(
        @PathVariable UUID projectId,
        @RequestHeader(
            value = "Last-Event-ID",
            required = false
        ) String lastEventId,
        @RequestParam(required = false) @Min(0) Long after,
        @RequestParam(required = false) UUID jobId,
        @RequestParam(required = false) UUID runId
    ) {
        Long resume = after;
        if (lastEventId != null && !lastEventId.isBlank()) {
            try {
                resume = Long.parseLong(lastEventId.trim());
            } catch (NumberFormatException e) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Last-Event-ID must be a sequence number"
                );
            }
            if (resume < 0) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "Last-Event-ID must not be negative"
                );
            }
        }
        return events.stream(
            projectId,
            resume,
            new EventStreamHub.StreamFilter(jobId, runId)
        );
    }

    @GetMapping("/api/v1/projects/{projectId}/events/export")
    @Operation(
        summary = "Download matching events as NDJSON (oldest first, at most 50,000)"
    )
    public void export(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID jobId,
        @RequestParam(required = false) UUID runId,
        @RequestParam(required = false) EventStage stage,
        @RequestParam(required = false) EventSeverity minSeverity,
        @RequestParam(required = false) @Size(max = 100) String agentId,
        @RequestParam(required = false) @Size(max = 200) String q,
        HttpServletResponse response
    ) throws IOException {
        OutputStream out = response.getOutputStream();
        events.export(
            projectId,
            filter(jobId, runId, stage, minSeverity, agentId, q),
            () -> {
                response.setContentType("application/x-ndjson");
                response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                response.setHeader("Content-Disposition", "attachment; filename=\"events-" + projectId + ".ndjson\"");
            },
            e -> {
                try {
                    out.write(json.writeValueAsBytes(e));
                    out.write('\n');
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            }
        );
        out.flush();
    }

    private static Filter filter(
        UUID jobId,
        UUID runId,
        EventStage stage,
        EventSeverity minSeverity,
        String agentId,
        String q
    ) {
        return new Filter(
            jobId,
            runId,
            stage,
            minSeverity,
            blankToNull(agentId),
            blankToNull(q)
        );
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
