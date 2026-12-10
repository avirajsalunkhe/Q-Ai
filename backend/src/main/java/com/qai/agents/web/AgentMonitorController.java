package com.qai.agents.web;

import com.qai.agents.AgentMonitorService;
import com.qai.agents.AgentMonitorService.AgentMonitor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Agents")
@SecurityRequirement(name = "bearer")
public class AgentMonitorController {

    private final AgentMonitorService monitor;

    public AgentMonitorController(AgentMonitorService monitor) {
        this.monitor = monitor;
    }

    @GetMapping("/api/v1/projects/{projectId}/agents/monitor")
    @Operation(
        summary = "Workers, queue state and agent tasks (only collected metrics; the rest is listed as unavailable)"
    )
    public AgentMonitor monitor(@PathVariable UUID projectId) {
        return monitor.monitor(projectId);
    }
}
