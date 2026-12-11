<!-- Requirement source for Phase 5: the phase prompt exactly as the owner gave it (session transcript). -->

# Q-AI — Phase 5: Autonomous Application Discovery Engine

Continue the existing Q-AI project and integrate the Playwright discovery engine with the existing agent orchestration, security and event systems.

## 1. Browser infrastructure

Implement a browser manager supporting:

- Chromium
- Firefox
- WebKit
- Installed Chrome and Edge channels where supported
- Headless mode by default
- Headed mode for authorized manual authentication and debugging
- Mobile and tablet emulation
- Isolated browser contexts
- Configurable browser concurrency
- Browser process cleanup
- Navigation and action timeouts

Reuse browser processes safely while isolating contexts, credentials and projects.

## 2. Authentication

Integrate existing authentication profiles.

Allow the user to authenticate manually when required, then securely capture reusable Playwright storage state.

Validate session expiration before exploration.

Never bypass CAPTCHA, MFA or application authorization.

## 3. Exploration engine

Automatically discover:

- Navigation menus.
- Breadcrumbs.
- Pages and routes.
- Tabs and subtabs.
- Accordions.
- Dialogs.
- Tables.
- Filters.
- Pagination.
- Forms.
- Input fields.
- Buttons.
- Validation attributes.
- Links.
- Permissions-related UI differences.
- Observed network requests.
- Application dependencies.

Use a bounded exploration queue with visited-state tracking.

Support configurable depth, maximum pages, maximum duration and concurrency.

## 4. Safe exploration policy

Discovery must be read-only by default.

Do not submit forms, create records, delete records, change settings, upload files or perform other state-changing actions.

Do not assume that GET requests or button labels guarantee read-only behavior.

Block unsafe or unclassified actions unless explicitly approved by the environment policy.

Use separate controlled test environments for mutation testing.

## 5. Evidence collection

Capture sanitized:

- DOM snapshots.
- Accessibility trees.
- Screenshots.
- Page titles.
- Breadcrumbs.
- Element locators.
- Form metadata.
- Observed API methods and routes.
- Response status codes.
- Relevant response schemas.
- Navigation relationships.
- Permission-related evidence.

Assign stable evidence IDs and content hashes.

Redact secrets, personal information and sensitive application data before storage or AI processing.

## 6. Application knowledge graph

Build a graph representing:

- Applications.
- Environments.
- Modules.
- Submodules.
- Pages.
- UI elements.
- Observed API endpoints.
- Dependencies.
- User roles.
- Evidence relationships.

Use canonical module IDs rather than folder names as identity.

Determine hierarchy using verified navigation, breadcrumbs and canonical route relationships.

Use human-readable UI names for display and normalized lowercase underscore names for generated paths.

Use URLs as supporting evidence, not the sole source of module names.

## 7. Duplicate and nested module handling

Handle:

- Re-exploration of an existing module.
- Child module scanned before its parent.
- Parent scanned after a child.
- Subsection URL provided as a module.
- Multiple URLs pointing to the same logical page.
- Identical display names in different branches.

Never create duplicate logical modules.

Preserve stable module identities during hierarchy corrections.

## 8. Exploration output

Produce a structured exploration report containing discovered pages, elements, API observations, relationships, evidence IDs, exploration limitations and incomplete areas.

Do not claim complete application coverage when pages are inaccessible or exploration is bounded.

## 9. Live events

Publish navigation, page discovery, agent activity, blocked actions, authentication status, evidence collection, errors and progress through the existing event system.

## 10. Acceptance criteria

Verify exploration against a controlled sample application containing nested modules, authentication, dynamic navigation, forms, APIs and restricted actions.

Verify headless operation, context isolation, cancellation, duplicate prevention and safe exploration.

Update documentation and Phase 6 handoff.
