package com.qai.analytics.web;

import com.qai.analytics.DashboardService;
import com.qai.analytics.DashboardService.Overview;
import com.qai.analytics.DashboardService.Trends;
import com.qai.analytics.ExplorerReadService;
import com.qai.analytics.InsightsService;
import com.qai.analytics.ExplorerReadService.ModuleTree;
import com.qai.analytics.ExplorerReadService.PageSummary;
import com.qai.common.web.PageResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Tag(name = "Dashboard")
@SecurityRequirement(name = "bearer")
public class DashboardController {

    private final DashboardService dashboard;
    private final ExplorerReadService explorer;
    private final InsightsService insights;

    public DashboardController(
        DashboardService dashboard,
        ExplorerReadService explorer,
        InsightsService insights
    ) {
        this.dashboard = dashboard;
        this.explorer = explorer;
        this.insights = insights;
    }

    @GetMapping("/api/v1/dashboard/overview")
    @Operation(
        summary = "Overview metrics for one project or every project the caller can read (computed from stored data)"
    )
    public Overview overview(
        @RequestParam(required = false) UUID projectId,
        @RequestParam(required = false) Integer days
    ) {
        return dashboard.overview(projectId, days);
    }

    @GetMapping("/api/v1/projects/{projectId}/analytics/insights")
    @Operation(
        summary = "Pass rates, durations (p50/p95), flaky trend, browsers, agents, AI tokens/cost, queues and workers; " +
            "each section says MEASURED or ESTIMATED"
    )
    public InsightsService.Insights insights(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer days
    ) {
        return insights.insights(projectId, days);
    }

    @GetMapping("/api/v1/projects/{projectId}/analytics/trends")
    @Operation(
        summary = "Daily results, jobs and AI usage (UTC days, zero-filled)"
    )
    public Trends trends(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer days
    ) {
        return dashboard.trends(projectId, days);
    }

    @GetMapping("/api/v1/projects/{projectId}/modules/tree")
    @Operation(
        summary = "Application module hierarchy with page, test case and script counts"
    )
    public ModuleTree moduleTree(@PathVariable UUID projectId) {
        return explorer.tree(projectId);
    }

    @GetMapping("/api/v1/projects/{projectId}/pages")
    @Operation(
        summary = "Discovered pages (canonical URLs); filter by module or unassigned=true"
    )
    public PageResponse<PageSummary> pages(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID moduleId,
        @RequestParam(defaultValue = "false") boolean unassigned,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return explorer.pages(projectId, moduleId, unassigned, page, size);
    }
}
