-- Phase 9: intelligent maintenance and change detection.
-- Additive except for one constraint change: test case versions may now come from MAINTENANCE (a locator repair
-- that only re-points evidence), so ck_test_case_versions_source is replaced by a wider check.

ALTER TABLE test_case_versions
  DROP CHECK ck_test_case_versions_source;

ALTER TABLE test_case_versions
  ADD CONSTRAINT ck_test_case_versions_source CHECK (
    source IS NULL OR source IN ('MANUAL', 'GENERATED', 'IMPORTED', 'MAINTENANCE')
  );

-- The knowledge graph is updated in place; a snapshot keeps what one exploration observed so the next one can be
-- compared with it. One snapshot per exploration (id = exploration job id).
CREATE TABLE graph_snapshots (
  id CHAR(36) NOT NULL COMMENT 'Exploration job id',
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NOT NULL,
  app_role VARCHAR(100) NOT NULL DEFAULT '' COMMENT 'Application role explored ("" = anonymous)',
  started_at DATETIME (6) NOT NULL COMMENT 'Exploration start',
  item_count INT NOT NULL DEFAULT 0,
  truncated BOOLEAN NOT NULL DEFAULT FALSE,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_graph_snapshots_project_id (project_id, id),
  KEY ix_graph_snapshots_scope (project_id, environment_id, app_role, started_at),
  CONSTRAINT fk_graph_snapshots_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE graph_snapshot_items (
  snapshot_id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  item_kind VARCHAR(16) NOT NULL,
  item_key CHAR(64) CHARACTER SET ascii NOT NULL COMMENT 'Stable identity within the kind',
  ref_id CHAR(36) NULL COMMENT 'Graph row (page, element, endpoint, module) at snapshot time',
  module_id CHAR(36) NULL,
  page_key CHAR(64) CHARACTER SET ascii NULL COMMENT 'Route hash of the page an element belongs to',
  fingerprint CHAR(64) CHARACTER SET ascii NOT NULL COMMENT 'Hash of the normalized, comparable state',
  detail JSON NOT NULL,
  PRIMARY KEY (snapshot_id, item_kind, item_key),
  KEY ix_graph_snapshot_items_project (project_id, snapshot_id),
  CONSTRAINT ck_graph_snapshot_items_kind CHECK (
    item_kind IN ('MODULE', 'PAGE', 'ELEMENT', 'ENDPOINT', 'ACCESS', 'NAVIGATION')
  ),
  CONSTRAINT fk_graph_snapshot_items_snapshot FOREIGN KEY (snapshot_id) REFERENCES graph_snapshots (id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- The comparison of an exploration with the previous one of the same environment and role.
CREATE TABLE change_reports (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NOT NULL,
  app_role VARCHAR(100) NOT NULL DEFAULT '',
  snapshot_id CHAR(36) NOT NULL,
  baseline_snapshot_id CHAR(36) NULL,
  exploration_state VARCHAR(24) NOT NULL COMMENT 'Job state of the exploration (SUCCEEDED verifies removals)',
  state VARCHAR(16) NOT NULL,
  counts JSON NOT NULL,
  regeneration VARCHAR(16) NOT NULL DEFAULT 'NONE',
  regeneration_note VARCHAR(500) NULL,
  script_run_id CHAR(36) NULL,
  affected_modules JSON NULL,
  created_at DATETIME (6) NOT NULL,
  processed_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_change_reports_project_id (project_id, id),
  UNIQUE KEY uk_change_reports_snapshot (project_id, snapshot_id),
  KEY ix_change_reports_created (project_id, created_at),
  CONSTRAINT ck_change_reports_state CHECK (state IN ('BASELINE', 'NO_CHANGES', 'CHANGES')),
  CONSTRAINT ck_change_reports_regeneration CHECK (
    regeneration IN ('NONE', 'SKIPPED', 'QUEUED', 'PENDING_REVIEW', 'FAILED')
  ),
  CONSTRAINT fk_change_reports_snapshot FOREIGN KEY (project_id, snapshot_id) REFERENCES graph_snapshots (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE change_items (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  report_id CHAR(36) NOT NULL,
  classification VARCHAR(16) NOT NULL,
  target_kind VARCHAR(16) NOT NULL,
  target_key CHAR(64) CHARACTER SET ascii NOT NULL,
  ref_id CHAR(36) NULL COMMENT 'Current graph row',
  previous_ref_id CHAR(36) NULL COMMENT 'Graph row in the baseline (differs for locator changes)',
  module_id CHAR(36) NULL,
  summary VARCHAR(500) NOT NULL,
  confidence VARCHAR(8) NOT NULL,
  verified BOOLEAN NOT NULL DEFAULT FALSE COMMENT 'TRUE only when the evidence confirms the change',
  affects_scripts BOOLEAN NOT NULL DEFAULT FALSE,
  before_state JSON NULL,
  after_state JSON NULL,
  impacted_cases JSON NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_change_items_project_id (project_id, id),
  KEY ix_change_items_report (project_id, report_id, classification),
  CONSTRAINT ck_change_items_classification CHECK (
    classification IN (
      'NEW', 'MODIFIED', 'REMOVED', 'LOCATOR', 'API_CONTRACT', 'BUSINESS_RULE', 'PERMISSION', 'VISUAL',
      'INTEGRATION', 'UNCERTAIN'
    )
  ),
  CONSTRAINT ck_change_items_confidence CHECK (confidence IN ('HIGH', 'MEDIUM', 'LOW')),
  CONSTRAINT fk_change_items_report FOREIGN KEY (project_id, report_id) REFERENCES change_reports (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Project maintenance policy (one row per project; defaults apply when absent).
CREATE TABLE maintenance_policies (
  project_id CHAR(36) NOT NULL,
  auto_regenerate BOOLEAN NOT NULL DEFAULT TRUE,
  auto_publish_repairs BOOLEAN NOT NULL DEFAULT FALSE,
  flaky_window INT NOT NULL DEFAULT 10,
  flaky_threshold INT NOT NULL DEFAULT 2,
  restore_after_passes INT NOT NULL DEFAULT 5,
  updated_by VARCHAR(128) NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (project_id),
  CONSTRAINT fk_maintenance_policies_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Proposed locator repairs: a case's evidence moves from a stale element to an equivalent one. The original
-- element row and the case's earlier version are never changed.
CREATE TABLE locator_repairs (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  test_case_id CHAR(36) NOT NULL,
  source VARCHAR(16) NOT NULL,
  report_id CHAR(36) NULL,
  execution_test_id CHAR(36) NULL,
  page_id CHAR(36) NULL,
  original_element_id CHAR(36) NOT NULL,
  original_locator VARCHAR(1000) NOT NULL,
  candidate_element_id CHAR(36) NOT NULL,
  candidate_locator VARCHAR(1000) NOT NULL,
  confidence VARCHAR(8) NOT NULL,
  rationale VARCHAR(1000) NOT NULL,
  checks JSON NOT NULL,
  state VARCHAR(16) NOT NULL,
  case_version_before INT NOT NULL,
  case_version_after INT NULL,
  script_run_id CHAR(36) NULL,
  error VARCHAR(1000) NULL,
  decided_by VARCHAR(128) NULL,
  decided_at DATETIME (6) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_locator_repairs_project_id (project_id, id),
  UNIQUE KEY uk_locator_repairs_pair (project_id, test_case_id, original_element_id, candidate_element_id),
  KEY ix_locator_repairs_state (project_id, state, created_at),
  CONSTRAINT ck_locator_repairs_source CHECK (source IN ('CHANGE_DETECTION', 'FAILURE')),
  CONSTRAINT ck_locator_repairs_state CHECK (
    state IN ('PROPOSED', 'APPLIED', 'PUBLISHED', 'REJECTED', 'FAILED', 'SUPERSEDED')
  ),
  CONSTRAINT ck_locator_repairs_confidence CHECK (confidence IN ('HIGH', 'MEDIUM', 'LOW')),
  CONSTRAINT fk_locator_repairs_case FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Failure analysis: every classification is an inference with evidence unless a person confirms it.
CREATE TABLE failure_analyses (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  run_id CHAR(36) NOT NULL,
  execution_test_id CHAR(36) NOT NULL,
  test_case_id CHAR(36) NULL,
  test_key CHAR(64) CHARACTER SET ascii NOT NULL,
  source VARCHAR(8) NOT NULL,
  category VARCHAR(24) NOT NULL,
  confidence VARCHAR(8) NOT NULL,
  basis VARCHAR(16) NOT NULL COMMENT 'SIGNAL (platform observation) or INFERENCE (pattern / AI)',
  summary VARCHAR(1000) NOT NULL,
  suggested_action VARCHAR(1000) NULL,
  evidence JSON NOT NULL,
  review VARCHAR(16) NOT NULL DEFAULT 'UNREVIEWED',
  reviewed_by VARCHAR(128) NULL,
  reviewed_at DATETIME (6) NULL,
  ai_job_id CHAR(36) NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_failure_analyses_project_id (project_id, id),
  UNIQUE KEY uk_failure_analyses_test (project_id, execution_test_id, source),
  KEY ix_failure_analyses_run (project_id, run_id),
  KEY ix_failure_analyses_category (project_id, category, created_at),
  CONSTRAINT ck_failure_analyses_source CHECK (source IN ('RULES', 'AI')),
  CONSTRAINT ck_failure_analyses_category CHECK (
    category IN (
      'APPLICATION_DEFECT', 'AUTOMATION_DEFECT', 'LOCATOR', 'ENVIRONMENT', 'AUTH', 'TEST_DATA', 'INFRASTRUCTURE',
      'FLAKY', 'UNKNOWN'
    )
  ),
  CONSTRAINT ck_failure_analyses_confidence CHECK (confidence IN ('HIGH', 'MEDIUM', 'LOW')),
  CONSTRAINT ck_failure_analyses_basis CHECK (basis IN ('SIGNAL', 'INFERENCE')),
  CONSTRAINT ck_failure_analyses_review CHECK (review IN ('UNREVIEWED', 'CONFIRMED', 'REJECTED')),
  CONSTRAINT fk_failure_analyses_test FOREIGN KEY (project_id, execution_test_id) REFERENCES execution_tests (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- AI failure-analysis requests (ai.orchestrate jobs with the failure-analysis agent).
CREATE TABLE failure_analysis_requests (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  run_id CHAR(36) NOT NULL,
  job_id CHAR(36) NOT NULL,
  state VARCHAR(16) NOT NULL,
  references_map JSON NOT NULL COMMENT 'Agent reference -> execution test id',
  error VARCHAR(1000) NULL,
  requested_by VARCHAR(128) NULL,
  created_at DATETIME (6) NOT NULL,
  finished_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_failure_analysis_requests_project_id (project_id, id),
  KEY ix_failure_analysis_requests_state (state, created_at),
  CONSTRAINT ck_failure_analysis_requests_state CHECK (state IN ('QUEUED', 'COMPLETED', 'FAILED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Flaky test management: history per test and browser target; quarantine is a decision of a person.
CREATE TABLE flaky_tests (
  project_id CHAR(36) NOT NULL,
  test_key CHAR(64) CHARACTER SET ascii NOT NULL,
  test_case_id CHAR(36) NULL,
  path VARCHAR(300) NOT NULL,
  title VARCHAR(1000) NOT NULL,
  project_name VARCHAR(64) NOT NULL,
  state VARCHAR(16) NOT NULL,
  runs_observed INT NOT NULL DEFAULT 0,
  flaky_runs INT NOT NULL DEFAULT 0,
  failed_runs INT NOT NULL DEFAULT 0,
  consecutive_passes INT NOT NULL DEFAULT 0,
  recent JSON NOT NULL COMMENT 'Latest final outcomes, newest last',
  last_flaky_at DATETIME (6) NULL,
  last_run_id CHAR(36) NULL,
  quarantined_at DATETIME (6) NULL,
  quarantined_by VARCHAR(128) NULL,
  reason VARCHAR(500) NULL,
  notes VARCHAR(2000) NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (project_id, test_key),
  KEY ix_flaky_tests_state (project_id, state),
  CONSTRAINT ck_flaky_tests_state CHECK (
    state IN ('STABLE', 'SUSPECTED', 'FLAKY', 'QUARANTINED', 'INVESTIGATING', 'RESTORED')
  ),
  CONSTRAINT fk_flaky_tests_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Finished execution runs already folded into flaky history and failure analysis (idempotent processing).
CREATE TABLE maintenance_processed_runs (
  run_id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  processed_at DATETIME (6) NOT NULL,
  PRIMARY KEY (run_id),
  KEY ix_maintenance_processed_runs_project (project_id, processed_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Repository reconciliation records (filesystem vs database vs manifests vs stored versions).
CREATE TABLE repository_reconciliations (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  publication_number INT NOT NULL,
  mode VARCHAR(8) NOT NULL,
  state VARCHAR(16) NOT NULL,
  counts JSON NOT NULL,
  findings JSON NOT NULL,
  requested_by VARCHAR(128) NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_repository_reconciliations_project_id (project_id, id),
  KEY ix_repository_reconciliations_created (project_id, created_at),
  CONSTRAINT ck_repository_reconciliations_mode CHECK (mode IN ('CHECK', 'REPAIR')),
  CONSTRAINT ck_repository_reconciliations_state CHECK (state IN ('CONSISTENT', 'REPAIRED', 'CONFLICTS', 'INCONSISTENT'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Optional Git integration: a local working repository per project; Q-AI commits, never pushes.
CREATE TABLE git_integrations (
  project_id CHAR(36) NOT NULL,
  enabled BOOLEAN NOT NULL DEFAULT FALSE,
  branch VARCHAR(200) NOT NULL DEFAULT 'qai/tests',
  protected_branches JSON NOT NULL,
  author_name VARCHAR(100) NOT NULL DEFAULT 'Q-AI',
  author_email VARCHAR(200) NOT NULL DEFAULT 'qai@localhost.invalid',
  last_publication INT NOT NULL DEFAULT 0,
  last_commit CHAR(40) CHARACTER SET ascii NULL,
  last_error VARCHAR(1000) NULL,
  updated_by VARCHAR(128) NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (project_id),
  CONSTRAINT fk_git_integrations_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE git_exports (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  publication_number INT NOT NULL,
  branch VARCHAR(200) NOT NULL,
  commit_sha CHAR(40) CHARACTER SET ascii NULL,
  state VARCHAR(16) NOT NULL,
  message VARCHAR(2000) NOT NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_git_exports_project_id (project_id, id),
  KEY ix_git_exports_created (project_id, created_at),
  CONSTRAINT ck_git_exports_state CHECK (state IN ('COMMITTED', 'NO_CHANGES', 'REFUSED', 'FAILED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
