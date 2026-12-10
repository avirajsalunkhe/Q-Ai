package com.qai.scheduling.web;

import com.qai.common.web.PageResponse;
import com.qai.scheduling.ScheduleQueryService;
import com.qai.scheduling.ScheduleQueryService.ScheduleSummary;
import com.qai.scheduling.ScheduleService;
import com.qai.scheduling.ScheduleService.ScheduleInput;
import com.qai.scheduling.ScheduleService.ScheduleView;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Schedules")
@SecurityRequirement(name = "bearer")
public class ScheduleController {

    private static final String BASE = "/api/v1/projects/{projectId}/schedules";

    private final ScheduleQueryService schedules;
    private final ScheduleService service;

    public ScheduleController(ScheduleQueryService schedules, ScheduleService service) {
        this.schedules = schedules;
        this.service = service;
    }

    @GetMapping(BASE)
    public PageResponse<ScheduleSummary> list(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return schedules.list(projectId, page, size);
    }

    @GetMapping(BASE + "/{scheduleId}")
    public ScheduleView get(@PathVariable UUID projectId, @PathVariable UUID scheduleId) {
        return service.get(projectId, scheduleId);
    }

    @PostMapping(BASE)
    @Operation(summary = "Schedule runs (cron in an IANA time zone; at most every 5 minutes)")
    public ResponseEntity<ScheduleView> create(@PathVariable UUID projectId, @RequestBody ScheduleInput input) {
        return ResponseEntity.status(201).body(service.create(projectId, input));
    }

    @PutMapping(BASE + "/{scheduleId}")
    public ScheduleView update(
        @PathVariable UUID projectId,
        @PathVariable UUID scheduleId,
        @RequestBody ScheduleInput input
    ) {
        return service.update(projectId, scheduleId, input);
    }

    @PostMapping(BASE + "/{scheduleId}/pause")
    public ScheduleView pause(@PathVariable UUID projectId, @PathVariable UUID scheduleId) {
        return service.pause(projectId, scheduleId);
    }

    @PostMapping(BASE + "/{scheduleId}/resume")
    public ScheduleView resume(@PathVariable UUID projectId, @PathVariable UUID scheduleId) {
        return service.resume(projectId, scheduleId);
    }

    @DeleteMapping(BASE + "/{scheduleId}")
    public ResponseEntity<Void> delete(@PathVariable UUID projectId, @PathVariable UUID scheduleId) {
        service.delete(projectId, scheduleId);
        return ResponseEntity.noContent().build();
    }
}
