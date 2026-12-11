<!-- Requirement source for Phase 2: the phase prompt exactly as the owner gave it (session transcript). -->

# Q-AI — Phase 2: Authentication, Security and Access Management

Continue the existing Q-AI project from Phase 1.

Before implementation, inspect the repository, AGENTS.md, architecture documentation, existing database migrations and shared contracts. Do not recreate the project or replace working infrastructure.

## 1. Authentication

Implement Spring Security-based authentication with:

- Secure login and logout.
- Short-lived JWT access tokens.
- Rotating refresh tokens.
- Refresh-token revocation.
- Password hashing using an approved adaptive password hashing algorithm.
- Password reset infrastructure.
- Account activation and deactivation.
- Login rate limiting.
- Session management.
- Configurable session expiration.
- Optional MFA-ready architecture.

Use secure cookie handling where appropriate and implement CSRF protection according to the authentication mechanism.

## 2. Authorization

Implement configurable role-based access control.

Default roles:

- SUPER_ADMIN
- PROJECT_ADMIN
- QA_ENGINEER
- TEST_EXECUTOR
- VIEWER

Define granular permissions for project management, credentials, exploration, generation, script editing, execution, reporting, scheduling, AI configuration and audit access.

Enforce permissions in the backend. Frontend visibility restrictions are not sufficient.

Every project-scoped resource must validate project membership and permissions.

## 3. Project management

Allow authorized users to:

- Create and manage multiple independent projects.
- Assign project members.
- Configure application names and descriptions.
- Define allowed application domains.
- Archive and restore projects.
- Configure project-level execution and generation policies.
- Configure artifact retention.
- Set project-level AI usage limits.

Prevent cross-project data leakage.

## 4. Environment management

Support multiple environments per project:

- Development
- QA
- Staging
- Custom

Store application URLs, API base URLs, allowed origins, environment variables, authentication profiles and execution restrictions.

Production environments must be blocked by default for automated mutation testing.

## 5. Credential vault

Implement encrypted storage for:

- Application usernames and passwords.
- AI provider API keys.
- API authentication tokens.
- Browser authentication state.
- Service credentials.

Use authenticated encryption and an externally supplied master encryption key.

Never return stored secret values through ordinary API responses.

Support secret rotation, revocation, masked display and access auditing.

## 6. Application authentication profiles

Support:

- Manual browser login.
- Username/password login.
- Cookie-based sessions.
- Token-based authentication.
- Saved Playwright storage state.
- Authorized test accounts for different application roles.

Keep Q-AI platform roles separate from the roles of the application being tested.

Do not bypass MFA, CAPTCHA or authentication controls. Pause for authorized user interaction when required.

## 7. Security infrastructure

Implement:

- Domain allowlists.
- SSRF protection.
- URL and redirect validation.
- Input validation.
- CORS policies.
- Request rate limiting.
- Secure HTTP headers.
- Secret redaction.
- File path traversal protection.
- Audit logging.
- Session isolation.
- Project-level access enforcement.

Block cloud metadata endpoints, unauthorized internal services and non-approved network destinations.

Allow private QA environments only through explicit administrator-approved network configuration.

## 8. Frontend

Implement login, user management, role management, project management, environment configuration and credential management screens.

Display masked credentials and enforce permission-based navigation.

## 9. Acceptance criteria

Verify:

- Authentication and token refresh.
- Permission enforcement.
- Cross-project isolation.
- Unauthorized API rejection.
- Secret encryption and masking.
- Credential access auditing.
- Environment and domain restrictions.

Add automated tests for these requirements.

Update architecture documents, migrations, API contracts and Phase 3 handoff documentation.

Preserve all working Phase 1 functionality.
