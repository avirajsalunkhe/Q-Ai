-- Phase 5: autonomous application discovery — application knowledge graph, evidence identity, manual sign-in.
-- Additive only (expand): existing rows are backfilled; Phase 4 code keeps working against this schema.

-- Modules: canonical identity is the id. slug (lowercase underscore) is unique among ACTIVE siblings and builds
-- generated paths; hierarchy_source records how the placement was verified so weaker evidence never moves it.
ALTER TABLE application_modules
  ADD COLUMN slug VARCHAR(63) NULL AFTER module_key,
  ADD COLUMN hierarchy_source VARCHAR(16) NOT NULL DEFAULT 'MANUAL' AFTER source,
  ADD COLUMN merged_into_id CHAR(36) NULL AFTER hierarchy_source;

UPDATE application_modules SET slug = LEFT(LOWER(module_key), 63) WHERE slug IS NULL;

ALTER TABLE application_modules
  MODIFY COLUMN slug VARCHAR(63) NOT NULL,
  ADD COLUMN parent_scope CHAR(36) AS (COALESCE(parent_module_id, '')) STORED,
  ADD COLUMN active_slug VARCHAR(63) AS (CASE WHEN status = 'ACTIVE' THEN slug END) STORED,
  ADD UNIQUE KEY uk_application_modules_sibling_slug (project_id, parent_scope, active_slug),
  DROP CHECK ck_application_modules_status,
  ADD CONSTRAINT ck_application_modules_status CHECK (status IN ('ACTIVE', 'DEPRECATED', 'REMOVED', 'MERGED')),
  ADD CONSTRAINT ck_application_modules_hierarchy CHECK (
    hierarchy_source IN ('MANUAL', 'BREADCRUMB', 'NAVIGATION', 'REQUEST', 'ROUTE')
  ),
  ADD CONSTRAINT fk_application_modules_merged FOREIGN KEY (project_id, merged_into_id) REFERENCES application_modules (project_id, id);

-- Evidence that maps to one canonical module: route templates (supporting evidence) and generated name paths
-- (so a module that moved is still found under its earlier path).
CREATE TABLE module_aliases (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  module_id CHAR(36) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  alias VARCHAR(1000) NOT NULL,
  alias_sha256 CHAR(64) CHARACTER SET ascii NOT NULL,
  created_at DATETIME(6) NOT NULL,
  last_seen_at DATETIME(6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_module_aliases (project_id, kind, alias_sha256),
  KEY ix_module_aliases_module (project_id, module_id),
  CONSTRAINT ck_module_aliases_kind CHECK (kind IN ('ROUTE', 'NAME_PATH')),
  CONSTRAINT fk_module_aliases_module FOREIGN KEY (project_id, module_id) REFERENCES application_modules (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Pages: one logical page per canonical route template and environment; every concrete URL is kept in page_urls.
ALTER TABLE application_pages
  ADD COLUMN route_key VARCHAR(1000) NULL AFTER url_sha256,
  ADD COLUMN route_sha256 CHAR(64) CHARACTER SET ascii NULL AFTER route_key,
  ADD COLUMN dom_signature CHAR(64) CHARACTER SET ascii NULL AFTER title,
  ADD COLUMN breadcrumbs JSON NULL AFTER dom_signature,
  ADD COLUMN headings JSON NULL AFTER breadcrumbs,
  ADD COLUMN http_status INT NULL AFTER headings,
  ADD COLUMN last_exploration_id CHAR(36) NULL AFTER http_status;

UPDATE application_pages SET route_key = LEFT(url, 1000), route_sha256 = url_sha256 WHERE route_sha256 IS NULL;

ALTER TABLE application_pages
  MODIFY COLUMN route_key VARCHAR(1000) NOT NULL,
  MODIFY COLUMN route_sha256 CHAR(64) CHARACTER SET ascii NOT NULL,
  ADD UNIQUE KEY uk_application_pages_route (project_id, environment_id, route_sha256);

CREATE TABLE page_urls (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  page_id CHAR(36) NOT NULL,
  url VARCHAR(2048) NOT NULL,
  url_sha256 CHAR(64) CHARACTER SET ascii NOT NULL,
  first_seen_at DATETIME(6) NOT NULL,
  last_seen_at DATETIME(6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_page_urls (project_id, page_id, url_sha256),
  CONSTRAINT fk_page_urls_page FOREIGN KEY (project_id, page_id) REFERENCES application_pages (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

CREATE TABLE ui_elements (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  page_id CHAR(36) NOT NULL,
  element_key CHAR(64) CHARACTER SET ascii NOT NULL COMMENT 'SHA-256 of kind and locator',
  kind VARCHAR(16) NOT NULL,
  role VARCHAR(40) NULL,
  name VARCHAR(200) NOT NULL,
  locator VARCHAR(500) NOT NULL,
  attributes JSON NULL,
  safety VARCHAR(16) NULL,
  revealed_by VARCHAR(500) NULL,
  first_seen_at DATETIME(6) NOT NULL,
  last_seen_at DATETIME(6) NOT NULL,
  last_exploration_id CHAR(36) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_ui_elements (project_id, page_id, element_key),
  CONSTRAINT ck_ui_elements_safety CHECK (safety IS NULL OR safety IN ('NAVIGATION', 'REVEAL', 'BLOCKED', 'UNCLASSIFIED')),
  CONSTRAINT fk_ui_elements_page FOREIGN KEY (project_id, page_id) REFERENCES application_pages (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Observed API endpoints (and third-party dependencies: hosts other than the application's).
CREATE TABLE api_endpoints (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  environment_id CHAR(36) NOT NULL,
  method VARCHAR(16) NOT NULL,
  host VARCHAR(255) NOT NULL,
  route VARCHAR(1000) NOT NULL,
  endpoint_sha256 CHAR(64) CHARACTER SET ascii NOT NULL,
  statuses JSON NOT NULL,
  content_type VARCHAR(127) NULL,
  response_shape JSON NULL,
  blocked BOOLEAN NOT NULL DEFAULT FALSE,
  first_seen_at DATETIME(6) NOT NULL,
  last_seen_at DATETIME(6) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_api_endpoints_project_id (project_id, id),
  UNIQUE KEY uk_api_endpoints (project_id, environment_id, endpoint_sha256),
  CONSTRAINT fk_api_endpoints_environment FOREIGN KEY (project_id, environment_id) REFERENCES environments (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Relationships of the knowledge graph. References are ids, or for NAVIGATES_TO targets the route hash of a page
-- (target pages may not be explored yet); readers join on application_pages.route_sha256.
CREATE TABLE graph_edges (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  from_kind VARCHAR(16) NOT NULL,
  from_ref VARCHAR(64) CHARACTER SET ascii NOT NULL,
  relation VARCHAR(16) NOT NULL,
  to_kind VARCHAR(16) NOT NULL,
  to_ref VARCHAR(64) CHARACTER SET ascii NOT NULL,
  first_seen_at DATETIME(6) NOT NULL,
  last_seen_at DATETIME(6) NOT NULL,
  last_exploration_id CHAR(36) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_graph_edges (project_id, from_ref, relation, to_ref),
  KEY ix_graph_edges_to (project_id, to_ref),
  CONSTRAINT ck_graph_edges_relation CHECK (relation IN ('NAVIGATES_TO', 'CALLS', 'EVIDENCED_BY', 'DEPENDS_ON')),
  CONSTRAINT ck_graph_edges_kinds CHECK (
    from_kind IN ('PAGE', 'MODULE') AND to_kind IN ('PAGE_ROUTE', 'ENDPOINT', 'EVIDENCE', 'MODULE')
  ),
  CONSTRAINT fk_graph_edges_project FOREIGN KEY (project_id) REFERENCES projects (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- What each application role (auth profile app_role; '' = anonymous) could reach: permission-related evidence.
CREATE TABLE page_access (
  project_id CHAR(36) NOT NULL,
  page_id CHAR(36) NOT NULL,
  app_role VARCHAR(100) NOT NULL,
  auth_profile_id CHAR(36) NULL,
  access VARCHAR(16) NOT NULL,
  http_status INT NULL,
  visible_elements INT NOT NULL DEFAULT 0,
  last_exploration_id CHAR(36) NULL,
  last_seen_at DATETIME(6) NOT NULL,
  PRIMARY KEY (project_id, page_id, app_role),
  CONSTRAINT ck_page_access CHECK (access IN ('VISIBLE', 'DENIED', 'LOGIN_REDIRECT', 'ERROR')),
  CONSTRAINT fk_page_access_page FOREIGN KEY (project_id, page_id) REFERENCES application_pages (project_id, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Evidence identity: content hash (deduplicated per exploration and kind).
ALTER TABLE exploration_evidence
  ADD COLUMN content_sha256 CHAR(64) CHARACTER SET ascii NULL AFTER summary,
  ADD UNIQUE KEY uk_exploration_evidence_content (project_id, exploration_job_id, kind, content_sha256);

ALTER TABLE exploration_jobs
  ADD COLUMN parent_job_id CHAR(36) NULL AFTER environment_id,
  ADD COLUMN auth_profile_id CHAR(36) NULL AFTER parent_job_id;

-- Manual sign-in requested by a running exploration (MFA/CAPTCHA/SSO are completed by a person, never bypassed).
CREATE TABLE auth_interactions (
  id CHAR(36) NOT NULL,
  project_id CHAR(36) NOT NULL,
  job_id CHAR(36) NOT NULL,
  auth_profile_id CHAR(36) NOT NULL,
  status VARCHAR(16) NOT NULL,
  reason VARCHAR(500) NULL,
  requested_at DATETIME(6) NOT NULL,
  expires_at DATETIME(6) NOT NULL,
  completed_at DATETIME(6) NULL,
  completed_by CHAR(36) NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_auth_interactions_project_id (project_id, id),
  KEY ix_auth_interactions_job (project_id, job_id, status),
  CONSTRAINT ck_auth_interactions_status CHECK (status IN ('PENDING', 'COMPLETED', 'CANCELLED', 'EXPIRED')),
  CONSTRAINT fk_auth_interactions_job FOREIGN KEY (project_id, job_id) REFERENCES jobs (project_id, id),
  CONSTRAINT fk_auth_interactions_profile FOREIGN KEY (project_id, auth_profile_id) REFERENCES auth_profiles (project_id, id),
  CONSTRAINT fk_auth_interactions_user FOREIGN KEY (completed_by) REFERENCES users (id) ON DELETE SET NULL
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci;

-- Captured Playwright sessions (STORAGE_STATE) can exceed 16 KB; other kinds keep their 16 000-byte limit in code.
ALTER TABLE credentials
  MODIFY COLUMN secret_ciphertext MEDIUMBLOB NOT NULL COMMENT 'Envelope-encrypted secret (AES-GCM). Plaintext is never stored or logged.';
