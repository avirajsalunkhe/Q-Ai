package com.qai.scheduling.web;

import com.qai.common.web.PageResponse;
import com.qai.scheduling.ScheduleQueryService;
import com.qai.scheduling.ScheduleQueryService.ScheduleSummary;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Schedules")
@SecurityRequirement(name = "bearer")
public class ScheduleController {

    private final ScheduleQueryService schedules;

    public ScheduleController(ScheduleQueryService schedules) {
        this.schedules = schedules;
    }

    @GetMapping("/api/v1/projects/{projectId}/schedules")
    public PageResponse<ScheduleSummary> list(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return schedules.list(projectId, page, size);
    }
}
