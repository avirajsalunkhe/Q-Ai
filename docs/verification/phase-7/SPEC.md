<!-- Requirement source for Phase 7: the phase prompt exactly as the owner gave it (session transcript). -->

# Q-AI — Phase 7: Playwright Script Generation and Repository Management

Continue the existing Q-AI project.

Implement a production-quality Playwright TypeScript generation pipeline that converts validated test cases into maintainable automation scripts.

## 1. Script generation

Generate scripts using:

- @playwright/test
- TypeScript
- Playwright fixtures
- Reusable helpers
- Page objects where beneficial
- Parameterized test data
- Environment-specific configuration
- Role-specific authentication profiles

Do not generate arbitrary standalone scripts that bypass the shared framework.

## 2. Repository structure

Generate files initially under:

workspace/temporary/{generation_job_id}/tests/

Publish validated files under:

workspace/projects/{project_id}/tests/

Required categories:

- ui/{module_path}/rendering.spec.ts
- ui/{module_path}/functionality.spec.ts
- api/{module_path}/
- integration/{module_path}/
- security/{module_path}/
- accessibility/{module_path}/
- performance/{module_path}/
- visual/{module_path}/

Maintain separate fixtures, helpers, test-data, manifests and baseline directories.

Generate additional files only when justified by size, responsibility or independent test behavior.

Do not create empty placeholder scripts for unsupported categories.

## 3. Naming and identity

Use normalized lowercase underscore directory names derived from verified application module names.

Preserve canonical module hierarchy.

Use stable test case IDs in generated tests through supported metadata or annotations.

Folder names must not be the authoritative source of test identity.

Prevent naming collisions and duplicate paths.

## 4. Playwright quality standards

Generated scripts must:

- Prefer semantic locators such as getByRole, getByLabel and stable test IDs.
- Use web-first assertions.
- Avoid unnecessary fixed waits.
- Avoid fragile XPath and positional selectors when better alternatives exist.
- Use isolated test contexts.
- Support parallel execution where safe.
- Avoid hard-coded credentials and environment URLs.
- Use meaningful test titles.
- Use deterministic assertions.
- Include test case traceability.
- Use explicit setup and cleanup where required.

Do not hide failures with unconditional retries, swallowed exceptions or meaningless assertions.

## 5. API and integration scripts

Generate API tests using Playwright APIRequestContext.

Use observed or documented endpoints and approved test data.

Validate status codes, response schemas, authorization and documented business behavior.

Do not invent endpoints.

Integration tests must validate meaningful interactions between verified components.

## 6. Security scripts

Generate authorized, non-destructive security checks such as:

- Authentication requirements.
- Role-based access restrictions.
- Session expiration behavior.
- Secure response headers.
- Approved input validation checks.
- Sensitive information exposure checks.

Do not generate destructive attacks, uncontrolled scanning or unauthorized exploitation.

## 7. Validation pipeline

Before publication, perform:

- TypeScript compilation.
- ESLint checks.
- AST-based policy validation.
- Import and dependency validation.
- Path validation.
- Secret scanning.
- Duplicate test ID detection.
- Test case-to-script traceability validation.
- Playwright test discovery using --list.
- Environment configuration validation.

Treat generated code as untrusted.

Restrict imports, filesystem access, subprocess execution and unauthorized network access.

Do not execute generated tests automatically unless execution is explicitly requested or allowed by a configured workflow.

## 8. Repair workflow

If validation fails:

- Collect sanitized diagnostics.
- Send only relevant errors to the repair agent.
- Apply bounded repair attempts.
- Revalidate.
- Quarantine unresolved scripts.

Do not publish invalid files.

## 9. Repository publication

Implement atomic versioned publication with:

- Content hashes.
- File manifests.
- Stable script IDs.
- Test case mappings.
- Version history.
- Publication timestamps.
- Rollback support.
- Concurrent update protection.

Use a recoverable publication protocol to maintain consistency between MySQL and filesystem state.

## 10. Repository dashboard

Provide a tree-based file explorer, syntax-highlighted code viewer, script metadata, validation results, version comparison and authorized editing.

Manual edits must pass the same validation pipeline.

## 11. Acceptance criteria

Verify generated scripts compile, are discoverable by Playwright, map to valid test cases and publish only after validation.

Verify repeated generation does not duplicate unchanged files.

Verify failed generation cannot corrupt the active repository.

Update documentation and handoff for Phase 8.
