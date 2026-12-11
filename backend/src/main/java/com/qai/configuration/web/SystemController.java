package com.qai.configuration.web;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.info.BuildProperties;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** Public, unauthenticated system endpoints. They expose no project data. */
@RestController
@RequestMapping("/api/v1/system")
@Tag(name = "System")
public class SystemController {

    public record SystemInfo(
        String name,
        String version,
        String contractVersion,
        int phase,
        Instant serverTime
    ) {}

    /** Last development phase whose features this build contains (see docs/IMPLEMENTATION_STATUS.md). */
    static final int IMPLEMENTED_PHASE = 10;

    private final String version;
    private final Clock clock;
    private final SystemStreamBroadcaster broadcaster;

    public SystemController(
        ObjectProvider<BuildProperties> buildProperties,
        Clock clock,
        SystemStreamBroadcaster broadcaster
    ) {
        BuildProperties build = buildProperties.getIfAvailable();
        this.version = build != null ? build.getVersion() : "dev";
        this.clock = clock;
        this.broadcaster = broadcaster;
    }

    @GetMapping("/info")
    @Operation(summary = "Platform name, version and contract version")
    public SystemInfo info() {
        return new SystemInfo("Q-AI", version, "v1", IMPLEMENTED_PHASE, clock.instant());
    }

    @GetMapping(path = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
        summary = "Server-Sent Events stream of system heartbeats (event: heartbeat)"
    )
    public SseEmitter stream() {
        return broadcaster.subscribe();
    }
}
