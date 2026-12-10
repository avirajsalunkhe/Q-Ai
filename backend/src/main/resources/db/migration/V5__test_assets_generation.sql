-- Q-AI V5: test cases and scripts (versioned), change sets, generation and repository manifests.
-- Versions are immutable rows; the parent's current_version points at the latest.
CREATE TABLE change_sets (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  source_job_id CHAR(36) NULL,
  kind VARCHAR(24) NOT NULL,
  status VARCHAR(16) NOT NULL,
  title VARCHAR(500) NULL,
  items JSON NOT NULL,
  decided_by_type VARCHAR(16) NULL,
  decided_by_id VARCHAR(128) NULL,
  decided_at DATETIME (6) NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_change_sets_project_id (project_id, id),
  KEY ix_change_sets_status (project_id, status, created_at),
  KEY ix_change_sets_job (project_id, source_job_id),
  CONSTRAINT ck_change_sets_kind CHECK (
    kind IN ('TEST_CASES', 'TEST_SCRIPTS', 'REPOSITORY')
  ),
  CONSTRAINT ck_change_sets_status CHECK (
    status IN (
      'PROPOSED',
      'APPROVED',
      'REJECTED',
      'APPLIED',
      'SUPERSEDED'
    )
  ),
  CONSTRAINT fk_change_sets_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_change_sets_job FOREIGN KEY (project_id, source_job_id) REFERENCES jobs (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE test_cases (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  module_id CHAR(36) NULL,
  case_key VARCHAR(32) NOT NULL COMMENT 'e.g. TC-42, unique per project',
  title VARCHAR(500) NOT NULL,
  priority VARCHAR(4) NOT NULL,
  status VARCHAR(16) NOT NULL,
  source VARCHAR(16) NOT NULL,
  current_version INT NOT NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (id),
  UNIQUE KEY uk_test_cases_project_id (project_id, id),
  UNIQUE KEY uk_test_cases_key (project_id, case_key),
  KEY ix_test_cases_module (project_id, module_id),
  KEY ix_test_cases_status (project_id, status),
  CONSTRAINT ck_test_cases_priority CHECK (priority IN ('P0', 'P1', 'P2', 'P3')),
  CONSTRAINT ck_test_cases_status CHECK (
    status IN ('DRAFT', 'ACTIVE', 'DEPRECATED', 'ARCHIVED')
  ),
  CONSTRAINT ck_test_cases_source CHECK (source IN ('MANUAL', 'GENERATED', 'IMPORTED')),
  CONSTRAINT fk_test_cases_project FOREIGN KEY (project_id) REFERENCES projects (id),
  CONSTRAINT fk_test_cases_module FOREIGN KEY (project_id, module_id) REFERENCES application_modules (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE test_case_versions (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  test_case_id CHAR(36) NOT NULL,
  version_number INT NOT NULL,
  title VARCHAR(500) NOT NULL,
  description TEXT NULL,
  preconditions TEXT NULL,
  priority VARCHAR(4) NOT NULL,
  steps JSON NOT NULL,
  tags JSON NULL,
  change_set_id CHAR(36) NULL,
  created_by VARCHAR(128) NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_test_case_versions_number (test_case_id, version_number),
  KEY ix_test_case_versions_project (project_id, test_case_id),
  CONSTRAINT ck_test_case_versions_number CHECK (version_number >= 1),
  CONSTRAINT fk_test_case_versions_case FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id) ON DELETE CASCADE,
  CONSTRAINT fk_test_case_versions_change_set FOREIGN KEY (project_id, change_set_id) REFERENCES change_sets (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE test_scripts (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  test_case_id CHAR(36) NULL,
  language VARCHAR(16) NOT NULL,
  framework VARCHAR(16) NOT NULL,
  script_path VARCHAR(512) CHARACTER
  SET
    ascii NOT NULL COMMENT 'Repository-relative, validated',
    status VARCHAR(16) NOT NULL,
    current_version INT NOT NULL,
    content_sha256 CHAR(64) CHARACTER
  SET
    ascii NOT NULL,
    created_at DATETIME (6) NOT NULL,
    updated_at DATETIME (6) NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (id),
    UNIQUE KEY uk_test_scripts_project_id (project_id, id),
    UNIQUE KEY uk_test_scripts_path (project_id, script_path),
    KEY ix_test_scripts_case (project_id, test_case_id),
    CONSTRAINT ck_test_scripts_language CHECK (language IN ('TYPESCRIPT')),
    CONSTRAINT ck_test_scripts_framework CHECK (framework IN ('PLAYWRIGHT')),
    CONSTRAINT ck_test_scripts_status CHECK (
      status IN ('DRAFT', 'ACTIVE', 'QUARANTINED', 'DEPRECATED')
    ),
    CONSTRAINT fk_test_scripts_project FOREIGN KEY (project_id) REFERENCES projects (id),
    CONSTRAINT fk_test_scripts_case FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE test_script_versions (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  test_script_id CHAR(36) NOT NULL,
  version_number INT NOT NULL,
  content_sha256 CHAR(64) CHARACTER
  SET
    ascii NOT NULL,
    storage_key VARCHAR(512) CHARACTER
  SET
    ascii NOT NULL COMMENT 'Location of the immutable content (REPOSITORIES area)',
    size_bytes BIGINT NOT NULL,
    change_set_id CHAR(36) NULL,
    created_by VARCHAR(128) NULL,
    created_at DATETIME (6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_test_script_versions_number (test_script_id, version_number),
    KEY ix_test_script_versions_project (project_id, test_script_id),
    CONSTRAINT ck_test_script_versions_number CHECK (version_number >= 1),
    CONSTRAINT fk_test_script_versions_script FOREIGN KEY (project_id, test_script_id) REFERENCES test_scripts (project_id, id) ON DELETE CASCADE,
    CONSTRAINT fk_test_script_versions_change_set FOREIGN KEY (project_id, change_set_id) REFERENCES change_sets (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE generation_jobs (
  id CHAR(36) NOT NULL COMMENT 'Shared primary key with jobs.id; state lives in jobs',
  project_id CHAR(36) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  input JSON NOT NULL,
  change_set_id CHAR(36) NULL,
  summary JSON NULL,
  created_at DATETIME (6) NOT NULL,
  updated_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_generation_jobs_project_id (project_id, id),
  KEY ix_generation_jobs_created (project_id, created_at),
  CONSTRAINT ck_generation_jobs_kind CHECK (kind IN ('TEST_CASES', 'TEST_SCRIPTS')),
  CONSTRAINT fk_generation_jobs_job FOREIGN KEY (project_id, id) REFERENCES jobs (project_id, id),
  CONSTRAINT fk_generation_jobs_change_set FOREIGN KEY (project_id, change_set_id) REFERENCES change_sets (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE generation_results (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  generation_job_id CHAR(36) NOT NULL,
  item_type VARCHAR(16) NOT NULL,
  status VARCHAR(16) NOT NULL,
  target_resource_id CHAR(36) NULL,
  content JSON NOT NULL,
  rejection_reason VARCHAR(2000) NULL,
  created_at DATETIME (6) NOT NULL,
  PRIMARY KEY (id),
  KEY ix_generation_results_job (project_id, generation_job_id, status),
  CONSTRAINT ck_generation_results_type CHECK (item_type IN ('TEST_CASE', 'TEST_SCRIPT')),
  CONSTRAINT ck_generation_results_status CHECK (status IN ('PROPOSED', 'ACCEPTED', 'REJECTED')),
  CONSTRAINT fk_generation_results_job FOREIGN KEY (project_id, generation_job_id) REFERENCES generation_jobs (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE repository_manifests (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  manifest_version INT NOT NULL,
  storage_key VARCHAR(512) CHARACTER
  SET
    ascii NOT NULL COMMENT 'Manifest file in the MANIFESTS area',
    content_sha256 CHAR(64) CHARACTER
  SET
    ascii NOT NULL,
    script_count INT NOT NULL,
    change_set_id CHAR(36) NULL,
    created_by VARCHAR(128) NULL,
    created_at DATETIME (6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_repository_manifests_project_id (project_id, id),
    UNIQUE KEY uk_repository_manifests_version (project_id, manifest_version),
    CONSTRAINT ck_repository_manifests_version CHECK (
      manifest_version >= 1
      AND script_count >= 0
    ),
    CONSTRAINT fk_repository_manifests_project FOREIGN KEY (project_id) REFERENCES projects (id),
    CONSTRAINT fk_repository_manifests_change_set FOREIGN KEY (project_id, change_set_id) REFERENCES change_sets (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;
