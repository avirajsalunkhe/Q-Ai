-- Phase 6: intelligent test case generation — full test case schema, evidence traceability, requirements,
-- duplicate detection and the generation policy.
-- Additive (expand) except the status vocabulary: ACTIVE becomes VALIDATED (the closest Phase 6 state).

-- Test cases: the current version's classification is denormalised here for filtering; the full content of every
-- version lives in test_case_versions.content. A case is identified as a scenario by (module_id, fingerprint).
ALTER TABLE test_cases
  MODIFY COLUMN status VARCHAR(24) NOT NULL COMMENT 'READY_FOR_AUTOMATION needs 20 characters',
  ADD COLUMN subcategory VARCHAR(24) NULL AFTER category,
  ADD COLUMN severity VARCHAR(12) NULL AFTER subcategory,
  ADD COLUMN basis VARCHAR(12) NULL AFTER severity,
  ADD COLUMN mutation_risk VARCHAR(12) NULL AFTER basis,
  ADD COLUMN automation_feasibility VARCHAR(16) NULL AFTER mutation_risk,
  ADD COLUMN confidence VARCHAR(8) NULL AFTER automation_feasibility,
  ADD COLUMN required_role VARCHAR(100) NULL AFTER confidence,
  ADD COLUMN fingerprint CHAR(64) CHARACTER SET ascii NULL AFTER required_role,
  ADD COLUMN content_sha256 CHAR(64) CHARACTER SET ascii NULL AFTER fingerprint,
  ADD COLUMN blocked_reason VARCHAR(500) NULL AFTER status,
  ADD COLUMN last_generation_job_id CHAR(36) NULL AFTER source,
  ADD KEY ix_test_cases_fingerprint (project_id, fingerprint),
  ADD KEY ix_test_cases_subcategory (project_id, subcategory),
  DROP CHECK ck_test_cases_status,
  DROP CHECK ck_test_cases_category;

UPDATE test_cases SET status = 'VALIDATED' WHERE status = 'ACTIVE';

ALTER TABLE test_cases
  ADD CONSTRAINT ck_test_cases_status CHECK (
    status IN ('DRAFT', 'VALIDATED', 'READY_FOR_AUTOMATION', 'AUTOMATED', 'BLOCKED', 'DEPRECATED', 'ARCHIVED')
  ),
  ADD CONSTRAINT ck_test_cases_category CHECK (
    category IS NULL OR category IN (
      'FUNCTIONAL', 'SMOKE', 'REGRESSION', 'UI', 'API', 'ACCESSIBILITY', 'PERFORMANCE', 'SECURITY', 'NEGATIVE',
      'BOUNDARY', 'END_TO_END', 'INTEGRATION', 'VISUAL'
    )
  ),
  ADD CONSTRAINT ck_test_cases_subcategory CHECK (
    subcategory IS NULL OR subcategory IN (
      'POSITIVE', 'NEGATIVE', 'BOUNDARY_VALUE', 'VALIDATION', 'EMPTY_STATE', 'ERROR_HANDLING', 'PERMISSION',
      'SESSION', 'DATA_CONSISTENCY', 'CROSS_BROWSER', 'BUSINESS_WORKFLOW'
    )
  ),
  ADD CONSTRAINT ck_test_cases_severity CHECK (severity IS NULL OR severity IN ('CRITICAL', 'MAJOR', 'MINOR', 'TRIVIAL')),
  ADD CONSTRAINT ck_test_cases_basis CHECK (basis IS NULL OR basis IN ('OBSERVED', 'DOCUMENTED', 'INFERRED', 'UNKNOWN')),
  ADD CONSTRAINT ck_test_cases_mutation_risk CHECK (
    mutation_risk IS NULL OR mutation_risk IN ('NONE', 'LOW', 'HIGH', 'DESTRUCTIVE')
  ),
  ADD CONSTRAINT ck_test_cases_feasibility CHECK (
    automation_feasibility IS NULL OR automation_feasibility IN ('AUTOMATABLE', 'PARTIAL', 'MANUAL_ONLY')
  ),
  ADD CONSTRAINT ck_test_cases_confidence CHECK (confidence IS NULL OR confidence IN ('HIGH', 'MEDIUM', 'LOW')),
  ADD CONSTRAINT ck_test_cases_blocked CHECK (status <> 'BLOCKED' OR blocked_reason IS NOT NULL);

-- Versions: the complete, schema-validated content (contract TestCaseContent) plus its identity hashes.
ALTER TABLE test_case_versions
  ADD COLUMN content JSON NULL AFTER tags,
  ADD COLUMN content_sha256 CHAR(64) CHARACTER SET ascii NULL AFTER content,
  ADD COLUMN fingerprint CHAR(64) CHARACTER SET ascii NULL AFTER content_sha256,
  ADD COLUMN source VARCHAR(16) NULL AFTER fingerprint,
  ADD COLUMN change_note VARCHAR(500) NULL AFTER source,
  ADD COLUMN generation_job_id CHAR(36) NULL AFTER change_note,
  ADD CONSTRAINT ck_test_case_versions_source CHECK (source IS NULL OR source IN ('MANUAL', 'GENERATED', 'IMPORTED'));

-- Traceability: what a case's current version references (rebuilt on every new version).
CREATE TABLE test_case_links (
  project_id CHAR(36) NOT NULL,
  test_case_id CHAR(36) NOT NULL,
  target_kind VARCHAR(16) NOT NULL,
  target_id CHAR(36) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  PRIMARY KEY (test_case_id, target_kind, target_id),
  KEY ix_test_case_links_target (project_id, target_kind, target_id),
  CONSTRAINT ck_test_case_links_kind CHECK (
    target_kind IN ('MODULE', 'PAGE', 'UI_ELEMENT', 'API_ENDPOINT', 'EVIDENCE', 'REQUIREMENT', 'TEST_CASE')
  ),
  CONSTRAINT fk_test_case_links_case FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Near-duplicates found by text similarity: flagged for review, never merged automatically.
CREATE TABLE test_case_similarities (
  project_id CHAR(36) NOT NULL,
  test_case_id CHAR(36) NOT NULL COMMENT 'The lower id of the pair',
  similar_case_id CHAR(36) NOT NULL,
  score DECIMAL(4, 3) NOT NULL,
  status VARCHAR(12) NOT NULL,
  created_at DATETIME(6) NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY (test_case_id, similar_case_id),
  KEY ix_test_case_similarities_project (project_id, status),
  CONSTRAINT ck_test_case_similarities_status CHECK (status IN ('OPEN', 'DISMISSED')),
  CONSTRAINT ck_test_case_similarities_pair CHECK (test_case_id < similar_case_id),
  CONSTRAINT fk_test_case_similarities_a FOREIGN KEY (project_id, test_case_id) REFERENCES test_cases (project_id, id) ON DELETE CASCADE,
  CONSTRAINT fk_test_case_similarities_b FOREIGN KEY (project_id, similar_case_id) REFERENCES test_cases (project_id, id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Generation inputs. Uploaded documents are untrusted text; content is kept for re-parsing and audit.
CREATE TABLE requirement_sources (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  kind VARCHAR(24) NOT NULL,
  name VARCHAR(200) NOT NULL,
  media_type VARCHAR(100) NOT NULL,
  size_bytes INT NOT NULL,
  content_sha256 CHAR(64) CHARACTER SET ascii NOT NULL,
  content MEDIUMTEXT NOT NULL,
  item_count INT NOT NULL,
  created_by VARCHAR(128) NULL,
  created_at DATETIME(6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_requirement_sources_project_id (project_id, id),
  UNIQUE KEY uk_requirement_sources_content (project_id, kind, content_sha256),
  CONSTRAINT ck_requirement_sources_kind CHECK (
    kind IN ('USER_STORIES', 'ACCEPTANCE_CRITERIA', 'REQUIREMENTS', 'BUSINESS_RULES', 'OPENAPI', 'CSV')
  ),
  CONSTRAINT fk_requirement_sources_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE requirements (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  source_id CHAR(36) NOT NULL,
  req_key VARCHAR(32) NOT NULL COMMENT 'e.g. REQ-7, unique per project',
  kind VARCHAR(24) NOT NULL,
  title VARCHAR(500) NOT NULL,
  body TEXT NULL,
  parent_id CHAR(36) NULL,
  module_id CHAR(36) NULL,
  external_ref VARCHAR(200) NULL,
  status VARCHAR(12) NOT NULL,
  fingerprint CHAR(64) CHARACTER SET ascii NOT NULL,
  decided_by VARCHAR(128) NULL,
  decided_at DATETIME(6) NULL,
  created_at DATETIME(6) NOT NULL,
  updated_at DATETIME(6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_requirements_project_id (project_id, id),
  UNIQUE KEY uk_requirements_key (project_id, req_key),
  UNIQUE KEY uk_requirements_fingerprint (project_id, fingerprint),
  KEY ix_requirements_source (project_id, source_id),
  KEY ix_requirements_kind (project_id, kind, status),
  CONSTRAINT ck_requirements_kind CHECK (
    kind IN ('REQUIREMENT', 'USER_STORY', 'ACCEPTANCE_CRITERION', 'BUSINESS_RULE', 'API_OPERATION')
  ),
  CONSTRAINT ck_requirements_status CHECK (status IN ('PROPOSED', 'APPROVED', 'REJECTED', 'RETIRED')),
  CONSTRAINT fk_requirements_source FOREIGN KEY (project_id, source_id) REFERENCES requirement_sources (project_id, id),
  CONSTRAINT fk_requirements_parent FOREIGN KEY (project_id, parent_id) REFERENCES requirements (project_id, id),
  CONSTRAINT fk_requirements_module FOREIGN KEY (project_id, module_id) REFERENCES application_modules (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Per-project generation policy (defaults apply while no row exists).
CREATE TABLE test_generation_policies (
  project_id CHAR(36) NOT NULL,
  auto_accept BOOLEAN NOT NULL DEFAULT TRUE,
  approve_high_risk BOOLEAN NOT NULL DEFAULT TRUE,
  approve_low_confidence BOOLEAN NOT NULL DEFAULT TRUE,
  approve_unverified BOOLEAN NOT NULL DEFAULT FALSE,
  max_cases_per_run INT NOT NULL DEFAULT 200,
  updated_by VARCHAR(128) NULL,
  updated_at DATETIME(6) NOT NULL,
  version BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (project_id),
  CONSTRAINT ck_test_generation_policies_max CHECK (max_cases_per_run BETWEEN 1 AND 1000),
  CONSTRAINT fk_test_generation_policies_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Generation results: one row per submitted draft with its deterministic outcome.
ALTER TABLE generation_results
  ADD COLUMN reason_code VARCHAR(32) NULL AFTER status,
  ADD COLUMN fingerprint CHAR(64) CHARACTER SET ascii NULL AFTER reason_code,
  ADD COLUMN module_id CHAR(36) NULL AFTER fingerprint,
  ADD COLUMN similar_case_id CHAR(36) NULL AFTER target_resource_id,
  ADD COLUMN agent VARCHAR(64) NULL AFTER similar_case_id,
  ADD COLUMN decided_by VARCHAR(128) NULL AFTER rejection_reason,
  ADD COLUMN decided_at DATETIME(6) NULL AFTER decided_by,
  ADD UNIQUE KEY uk_generation_results_project_id (project_id, id),
  DROP CHECK ck_generation_results_status;

ALTER TABLE generation_results
  ADD CONSTRAINT ck_generation_results_status CHECK (
    status IN ('PROPOSED', 'ACCEPTED', 'REJECTED', 'DUPLICATE', 'UNCHANGED', 'INVALID')
  );
