<!-- Requirement source for Phase 6: the phase prompt exactly as the owner gave it (session transcript). -->

# Q-AI — Phase 6: Intelligent Test Case Generation

Continue the existing Q-AI project. Integrate test case generation with exploration evidence, the multi-agent engine, database and dashboard.

## 1. Test generation inputs

Support generation from:

- Application URL.
- Exploration evidence.
- Natural language prompts.
- User stories.
- Acceptance criteria.
- Uploaded requirements.
- OpenAPI specifications.
- Existing test cases.
- Approved application business rules.

Treat imported documents and application content as untrusted data.

## 2. Test design agents

Use specialized agents for:

- UI rendering.
- UI functionality.
- API testing.
- Integration testing.
- Security testing.
- Accessibility.
- Visual regression.
- Performance.
- End-to-end workflows.

Activate only the requested or relevant agents.

## 3. Scenario generation

Generate applicable:

- Positive scenarios.
- Negative scenarios.
- Boundary-value scenarios.
- Validation scenarios.
- Empty-state scenarios.
- Error-handling scenarios.
- Permission-based scenarios.
- Session-related scenarios.
- Data consistency scenarios.
- Cross-browser scenarios.
- Business workflow scenarios.

Use evidence-based generation. Do not invent application behavior, endpoints, business rules or expected outcomes.

## 4. Test case schema

Every test case must include:

- Stable test case ID.
- Project ID.
- Module ID.
- Title.
- Description.
- Category.
- Subcategory.
- Priority.
- Severity.
- Tags.
- Preconditions.
- Test data requirements.
- Ordered test steps.
- Expected results.
- Evidence references.
- Required application role.
- Environment restrictions.
- Mutation risk classification.
- Automation feasibility.
- Confidence level.
- Dependencies.
- Version.
- Lifecycle status.

Support DRAFT, VALIDATED, READY_FOR_AUTOMATION, AUTOMATED, BLOCKED, DEPRECATED and ARCHIVED states.

## 5. Evidence validation

Distinguish between:

- Observed behavior.
- Documented requirements.
- Inferred behavior.
- Unknown behavior.

Unverified assumptions must be marked clearly.

Do not convert uncertain assumptions into executable assertions without sufficient evidence or approved requirements.

## 6. Deduplication

Implement deterministic and semantic duplicate detection.

Use stable scenario fingerprints based on module identity, intent, preconditions, action and expected outcome.

Avoid generating duplicate test cases across categories unless the distinct testing objective requires them.

Preserve existing IDs when test cases are updated.

## 7. Coverage intelligence

Build a traceability matrix connecting:

- Requirements.
- Application pages.
- UI elements.
- Observed endpoints.
- Business rules.
- Test cases.
- Generated scripts.

Display discovered coverage, requirements coverage, automation coverage and known gaps separately.

Do not represent discovered coverage as proof of complete application coverage.

## 8. Test case management

Implement:

- Test case listing.
- Filtering and searching.
- Module hierarchy.
- Manual creation and editing.
- Bulk actions.
- Version history.
- Evidence viewer.
- Automation status.
- Excel, CSV and JSON export.
- Validated import.
- Change comparison.

Maintain MySQL as the authoritative source of test case records.

## 9. Generation policy

Support automatic generation by default.

Allow configurable approval requirements for high-risk or uncertain scenarios.

Blocked or incomplete test cases must not be silently marked as automated.

## 10. Acceptance criteria

Verify structured generation, schema validation, evidence traceability, duplicate prevention, stable IDs, test case versioning, category filtering and import/export.

Verify that repeated generation of unchanged evidence does not create duplicate cases.

Update documentation and handoff for Phase 7.
