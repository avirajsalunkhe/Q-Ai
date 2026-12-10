-- Q-AI V14 (Phase 7): Playwright script generation runs, the case <-> script mapping, versioned atomic
-- repository publications (journal + head) and quarantined code. Expand-only: new tables and nullable or
-- defaulted columns, so the previous release keeps working against this schema.

ALTER TABLE test_scripts
  ADD COLUMN kind VARCHAR(16) NOT NULL DEFAULT 'SPEC' COMMENT 'SPEC, FIXTURE, HELPER, TEST_DATA, CONFIG, MANIFEST, DOC' AFTER framework,
  ADD COLUMN category VARCHAR(24) NULL COMMENT 'Top-level folder of a spec: ui, api, security, ...' AFTER kind,
  ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'GENERATED' COMMENT 'Source of the current version' AFTER status,
  ADD COLUMN size_bytes BIGINT NOT NULL DEFAULT 0 AFTER content_sha256,
  ADD KEY ix_test_scripts_active (project_id, status, kind),
  ADD CONSTRAINT ck_test_scripts_kind CHECK (
    kind IN ('SPEC', 'FIXTURE', 'HELPER', 'TEST_DATA', 'CONFIG', 'MANIFEST', 'DOC')
  ),
  ADD CONSTRAINT ck_test_scripts_source CHECK (source IN ('GENERATED', 'MANUAL', 'ROLLBACK'));

ALTER TABLE test_script_versions
  ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'GENERATED' AFTER size_bytes,
  ADD COLUMN publication_number INT NULL AFTER source,
  ADD COLUMN run_id CHAR(36) NULL AFTER publication_number,
  ADD CONSTRAINT ck_test_script_versions_source CHECK (source IN ('GENERATED', 'MANUAL', 'ROLLBACK'));

-- One script generation (GENERATE) or manual-edit validation (VALIDATE) run. It spans several jobs:
-- script.build (automation) and, when AI authoring or repair is needed, script.author (ai).
CREATE TABLE script_runs (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  state VARCHAR(16) NOT NULL,
  attempt INT NOT NULL DEFAULT 0 COMMENT 'script.build attempts so far',
  repairs INT NOT NULL DEFAULT 0 COMMENT 'script.author rounds so far',
  input JSON NOT NULL,
  target_script_id CHAR(36) NULL COMMENT 'VALIDATE: the edited file',
  target_path VARCHAR(300) CHARACTER SET ascii NULL,
  base_version INT NULL COMMENT 'VALIDATE: version the edit was made on',
  candidate_key VARCHAR(512) CHARACTER SET ascii NULL COMMENT 'VALIDATE: edited content (TMP_GENERATION area)',
  base_publication INT NOT NULL DEFAULT 0 COMMENT 'Repository head the run was built against',
  job_id CHAR(36) NULL COMMENT 'The job the run currently waits for',
  authored JSON NULL COMMENT 'Bodies written by the script-authoring agent, by case id',
  pending JSON NULL COMMENT 'Cases waiting for authoring or repair, with sanitized diagnostics',
  totals JSON NOT NULL,
  checks JSON NULL,
  diagnostics JSON NULL,
  publication_number INT NULL,
  error VARCHAR(2000) NULL,
  requested_by VARCHAR(128) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  finished_at DATETIME (6) NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_script_runs_project_id (project_id, id),
  KEY ix_script_runs_created (project_id, created_at),
  KEY ix_script_runs_state (state, updated_at),
  KEY ix_script_runs_job (job_id),
  CONSTRAINT ck_script_runs_kind CHECK (kind IN ('GENERATE', 'VALIDATE')),
  CONSTRAINT ck_script_runs_state CHECK (
    state IN (
      'QUEUED', 'BUILDING', 'AUTHORING', 'PUBLISHING', 'REJECTING', 'PUBLISHED', 'NO_CHANGES', 'REJECTED', 'FAILED',
      'CANCELLED'
    )
  ),
  CONSTRAINT fk_script_runs_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_script_runs_script FOREIGN KEY (project_id, target_script_id) REFERENCES test_scripts (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- The published repository version of a project. Locked FOR UPDATE by every publication (one at a time).
CREATE TABLE repository_heads (
  project_id CHAR(36) NOT NULL,
  publication_number INT NOT NULL DEFAULT 0,
  manifest_sha256 CHAR(64) CHARACTER SET ascii NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (project_id),
  CONSTRAINT fk_repository_heads_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Publication journal: PREPARED (plan recorded, files not yet swapped) -> COMMITTED, or ABORTED. Recovery reads
-- the plan to finish or abort a publication interrupted between the filesystem swap and the database commit.
CREATE TABLE repository_publications (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  publication_number INT NOT NULL,
  base_number INT NOT NULL,
  kind VARCHAR(16) NOT NULL,
  state VARCHAR(16) NOT NULL,
  run_id CHAR(36) NULL,
  rollback_of INT NULL,
  plan JSON NOT NULL COMMENT 'Every file of the new tree: path, hash, kind, source, case mappings',
  manifest_sha256 CHAR(64) CHARACTER SET ascii NULL,
  added INT NOT NULL DEFAULT 0,
  updated INT NOT NULL DEFAULT 0,
  removed INT NOT NULL DEFAULT 0,
  file_count INT NOT NULL DEFAULT 0,
  error VARCHAR(2000) NULL,
  created_by VARCHAR(128) NULL,
  created_at DATETIME (6) NOT NULL,
  finished_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_repository_publications_number (project_id, publication_number),
  KEY ix_repository_publications_state (state, created_at),
  CONSTRAINT ck_repository_publications_kind CHECK (kind IN ('GENERATE', 'EDIT', 'ROLLBACK', 'RESTORE')),
  CONSTRAINT ck_repository_publications_state CHECK (state IN ('PREPARED', 'COMMITTED', 'ABORTED')),
  CONSTRAINT ck_repository_publications_number CHECK (publication_number >= 1 AND base_number >= 0),
  CONSTRAINT fk_repository_publications_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_repository_publications_run FOREIGN KEY (project_id, run_id) REFERENCES script_runs (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Which active spec automates which test case (one script per case; a spec holds many cases).
CREATE TABLE test_script_cases (
  project_id CHAR(36) NOT NULL,
  test_case_id CHAR(36) NOT NULL,
  test_script_id CHAR(36) NOT NULL,
  test_title VARCHAR(600) NOT NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (project_id, test_case_id),
  KEY ix_test_script_cases_script (project_id, test_script_id),
  CONSTRAINT fk_test_script_cases_script FOREIGN KEY (project_id, test_script_id) REFERENCES test_scripts (project_id, id) ON DELETE CASCADE,
  CONSTRAINT fk_test_script_cases_case FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Code that still failed validation after the allowed repairs (never published). Content lives in QUARANTINE.
CREATE TABLE script_quarantine (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  run_id CHAR(36) NOT NULL,
  test_case_id CHAR(36) NULL,
  path VARCHAR(300) NULL,
  stage VARCHAR(32) NOT NULL,
  diagnostics JSON NOT NULL,
  storage_key VARCHAR(512) CHARACTER SET ascii NULL,
  content_sha256 CHAR(64) CHARACTER SET ascii NULL,
  created_at DATETIME (6) NOT NULL,
  resolved_at DATETIME (6) NULL,
  PRIMARY KEY (id),
  KEY ix_script_quarantine_open (project_id, resolved_at, created_at),
  KEY ix_script_quarantine_case (project_id, test_case_id),
  CONSTRAINT fk_script_quarantine_run FOREIGN KEY (project_id, run_id) REFERENCES script_runs (project_id, id) ON DELETE CASCADE,
  CONSTRAINT fk_script_quarantine_case FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Phase 1 scripts with a single test case keep their mapping.
INSERT INTO test_script_cases (project_id, test_case_id, test_script_id, test_title, created_at)
SELECT s.project_id, s.test_case_id, s.id, s.script_path, s.created_at
FROM test_scripts s
WHERE s.test_case_id IS NOT NULL AND s.status <> 'DEPRECATED'
  AND s.id = (
    SELECT MIN(s2.id) FROM test_scripts s2
    WHERE s2.project_id = s.project_id AND s2.test_case_id = s.test_case_id AND s2.status <> 'DEPRECATED'
  );
