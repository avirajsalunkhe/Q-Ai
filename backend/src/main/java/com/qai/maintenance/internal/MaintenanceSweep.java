package com.qai.maintenance.internal;

import com.qai.audit.AuditService.Actor;
import com.qai.maintenance.MaintenanceService;
import com.qai.maintenance.TestHealthService;
import com.qai.testrepository.GitExportService;
import com.qai.testrepository.RepositoryReconciliationService;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Scheduled maintenance: compares finished explorations and acts on change reports, follows applied locator repairs,
 * folds finished runs into test health and collects AI analyses, commits new repository versions to Git where it is
 * enabled, and periodically checks every published repository for inconsistencies (check only; repairs are a
 * person's decision). Each step is idempotent, so several backend instances may run it.
 */
@Component
public class MaintenanceSweep {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceSweep.class);

    private final MaintenanceService maintenance;
    private final TestHealthService health;
    private final GitExportService git;
    private final RepositoryReconciliationService reconciliation;
    private final NamedParameterJdbcTemplate jdbc;

    public MaintenanceSweep(
        MaintenanceService maintenance,
        TestHealthService health,
        GitExportService git,
        RepositoryReconciliationService reconciliation,
        NamedParameterJdbcTemplate jdbc
    ) {
        this.maintenance = maintenance;
        this.health = health;
        this.git = git;
        this.reconciliation = reconciliation;
        this.jdbc = jdbc;
    }

    @Scheduled(
        fixedDelayString = "${qai.maintenance.sweep-interval:PT30S}",
        initialDelayString = "${qai.maintenance.sweep-initial-delay:PT20S}"
    )
    public void sweep() {
        try {
            int reports = maintenance.processChanges();
            int repairs = 0;
            for (UUID projectId : maintenance.projectsWithAppliedRepairs()) repairs += maintenance.followRepairs(projectId);
            int runs = health.processRuns();
            int ai = health.followAi();
            int exports = 0;
            for (UUID projectId : git.behind()) {
                git.exportAs(projectId, Actor.system("maintenance"));
                exports++;
            }
            if (reports + repairs + runs + ai + exports > 0) log.info(
                "Maintenance: {} change report(s), {} repair(s), {} run(s), {} AI analysis request(s), {} Git export(s)",
                reports,
                repairs,
                runs,
                ai,
                exports
            );
        } catch (RuntimeException e) {
            log.error("Maintenance sweep failed; will retry next cycle", e);
        }
    }

    @Scheduled(
        fixedDelayString = "${qai.maintenance.reconcile-interval:PT6H}",
        initialDelayString = "${qai.maintenance.reconcile-initial-delay:PT10M}"
    )
    public void checkRepositories() {
        List<String> projects = jdbc.queryForList(
            "SELECT h.project_id FROM repository_heads h JOIN projects p ON p.id = h.project_id WHERE h.publication_number > 0 " +
                "AND p.status = 'ACTIVE' LIMIT 500",
            new MapSqlParameterSource(),
            String.class
        );
        for (String id : projects) {
            try {
                reconciliation.reconcileSystem(UUID.fromString(id), false, "maintenance");
            } catch (RuntimeException e) {
                log.warn("Repository check of project {} failed: {}", id, e.getMessage());
            }
        }
    }
}
