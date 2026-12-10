package com.qai.maintenance.web;

import com.qai.common.web.PageResponse;
import com.qai.discovery.ChangeDetectionService;
import com.qai.discovery.ChangeDetectionService.ReportDetail;
import com.qai.discovery.ChangeDetectionService.ReportSummary;
import com.qai.maintenance.MaintenanceService;
import com.qai.maintenance.MaintenanceService.Policy;
import com.qai.maintenance.MaintenanceService.Repair;
import com.qai.maintenance.TestHealthService;
import com.qai.maintenance.TestHealthService.AiRequest;
import com.qai.maintenance.TestHealthService.Analysis;
import com.qai.maintenance.TestHealthService.Decision;
import com.qai.maintenance.TestHealthService.FlakyTest;
import com.qai.testrepository.GitExportService;
import com.qai.testrepository.GitExportService.Export;
import com.qai.testrepository.GitExportService.Settings;
import com.qai.testrepository.GitExportService.SettingsInput;
import com.qai.testrepository.RepositoryReconciliationService;
import com.qai.testrepository.RepositoryReconciliationService.Reconciliation;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Intelligent maintenance (Phase 9): change reports, repairs, failure analysis, flaky tests, reconciliation, Git. */
@RestController
@Tag(name = "Maintenance")
@SecurityRequirement(name = "bearer")
public class MaintenanceController {

    private static final String BASE =
        "/api/v1/projects/{projectId}/maintenance";

    private final ChangeDetectionService changes;
    private final MaintenanceService maintenance;
    private final TestHealthService health;
    private final RepositoryReconciliationService reconciliation;
    private final GitExportService git;

    public MaintenanceController(
        ChangeDetectionService changes,
        MaintenanceService maintenance,
        TestHealthService health,
        RepositoryReconciliationService reconciliation,
        GitExportService git
    ) {
        this.changes = changes;
        this.maintenance = maintenance;
        this.health = health;
        this.reconciliation = reconciliation;
        this.git = git;
    }

    // --- change detection -------------------------------------------------------------------------------------

    @GetMapping(BASE + "/change-reports")
    @Operation(
        summary = "Change reports: each exploration compared with the previous one of its environment and role"
    )
    public PageResponse<ReportSummary> reports(
        @PathVariable UUID projectId,
        @RequestParam(required = false) Integer page,
        @RequestParam(required = false) Integer size
    ) {
        return changes.reports(projectId, page, size);
    }

    @GetMapping(BASE + "/change-reports/{reportId}")
    @Operation(
        summary = "A change report with its classified changes and the test cases they affect"
    )
    public ReportDetail report(
        @PathVariable UUID projectId,
        @PathVariable UUID reportId
    ) {
        return changes.report(projectId, reportId);
    }

    @GetMapping(BASE + "/policy")
    public Policy policy(@PathVariable UUID projectId) {
        return maintenance.policy(projectId);
    }

    @PutMapping(BASE + "/policy")
    @Operation(
        summary = "Maintenance policy: automatic regeneration, auto-publishing of high-confidence repairs, flaky thresholds"
    )
    public Policy updatePolicy(
        @PathVariable UUID projectId,
        @RequestBody Policy policy
    ) {
        return maintenance.updatePolicy(projectId, policy);
    }

    // --- locator repairs --------------------------------------------------------------------------------------

    @GetMapping(BASE + "/repairs")
    public List<Repair> repairs(
        @PathVariable UUID projectId,
        @RequestParam(required = false) String state
    ) {
        return maintenance.repairs(projectId, state);
    }

    @PostMapping(BASE + "/repairs/{repairId}/approve")
    @Operation(
        summary = "Apply a proposed locator repair; its module is regenerated and validated before publication"
    )
    public Repair approve(
        @PathVariable UUID projectId,
        @PathVariable UUID repairId
    ) {
        return maintenance.approve(projectId, repairId);
    }

    @PostMapping(BASE + "/repairs/{repairId}/reject")
    public Repair reject(
        @PathVariable UUID projectId,
        @PathVariable UUID repairId
    ) {
        return maintenance.reject(projectId, repairId);
    }

    // --- failure analysis -------------------------------------------------------------------------------------

    @GetMapping(BASE + "/failures")
    @Operation(
        summary = "Failure analyses (rules and AI); every classification is an inference until a person confirms it"
    )
    public List<Analysis> failures(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID runId,
        @RequestParam(required = false) String category
    ) {
        return health.analyses(projectId, runId, category);
    }

    @PostMapping(BASE + "/failures/{analysisId}/review")
    public Analysis review(
        @PathVariable UUID projectId,
        @PathVariable UUID analysisId,
        @RequestBody Map<String, String> body
    ) {
        return health.review(
            projectId,
            analysisId,
            body == null ? null : body.get("review")
        );
    }

    @PostMapping(BASE + "/failures/ai")
    @Operation(
        summary = "Ask the failure-analysis agent about a run's failures (an ai.orchestrate job)"
    )
    public ResponseEntity<AiRequest> requestAi(
        @PathVariable UUID projectId,
        @RequestBody Map<String, UUID> body
    ) {
        return ResponseEntity.accepted().body(
            health.requestAi(projectId, body == null ? null : body.get("runId"))
        );
    }

    @GetMapping(BASE + "/failures/ai")
    public List<AiRequest> aiRequests(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID runId
    ) {
        return health.aiRequests(projectId, runId);
    }

    // --- flaky tests ------------------------------------------------------------------------------------------

    @GetMapping(BASE + "/flaky")
    public List<FlakyTest> flaky(
        @PathVariable UUID projectId,
        @RequestParam(required = false) String state
    ) {
        return health.flaky(projectId, state);
    }

    @PostMapping(BASE + "/flaky/{testKey}/decision")
    @Operation(
        summary = "Quarantine (keeps running, reported separately), investigate or restore a test"
    )
    public FlakyTest decide(
        @PathVariable UUID projectId,
        @PathVariable String testKey,
        @RequestBody Decision decision
    ) {
        return health.decide(projectId, testKey, decision);
    }

    @PostMapping(BASE + "/flaky/{testKey}/rerun")
    @Operation(
        summary = "Controlled re-run of one test with bounded retries (0-3)"
    )
    public ResponseEntity<Map<String, UUID>> rerun(
        @PathVariable UUID projectId,
        @PathVariable String testKey,
        @RequestBody(required = false) Map<String, Integer> body
    ) {
        int retries =
            body == null || body.get("retries") == null
                ? 2
                : body.get("retries");
        return ResponseEntity.accepted().body(
            Map.of("runId", health.rerun(projectId, testKey, retries))
        );
    }

    // --- repository reconciliation and Git --------------------------------------------------------------------

    @PostMapping(BASE + "/reconciliations")
    @Operation(
        summary = "Compare the repository folder, database, manifests and stored versions; REPAIR quarantines and restores"
    )
    public Reconciliation reconcile(
        @PathVariable UUID projectId,
        @RequestBody(required = false) Map<String, String> body
    ) {
        boolean repair = body != null && "REPAIR".equals(body.get("mode"));
        return reconciliation.reconcile(projectId, repair);
    }

    @GetMapping(BASE + "/reconciliations")
    public List<Reconciliation> reconciliations(@PathVariable UUID projectId) {
        return reconciliation.history(projectId, 20);
    }

    @GetMapping(BASE + "/git")
    public Settings gitSettings(@PathVariable UUID projectId) {
        return git.settings(projectId);
    }

    @PutMapping(BASE + "/git")
    @Operation(
        summary = "Git integration: local working repository, unprotected branch, author; Q-AI never pushes"
    )
    public Settings updateGit(
        @PathVariable UUID projectId,
        @RequestBody SettingsInput in
    ) {
        return git.update(projectId, in);
    }

    @PostMapping(BASE + "/git/export")
    @Operation(
        summary = "Commit the current repository version to the Git branch (refused when the branch has foreign changes)"
    )
    public Export export(@PathVariable UUID projectId) {
        return git.export(projectId);
    }

    @PostMapping(BASE + "/git/acknowledge")
    @Operation(
        summary = "Clear a refused or failed export after resolving it, so exports resume"
    )
    public Settings acknowledge(@PathVariable UUID projectId) {
        return git.acknowledge(projectId);
    }

    @GetMapping(BASE + "/git/exports")
    public List<Export> exports(@PathVariable UUID projectId) {
        return git.exports(projectId, 50);
    }
}
