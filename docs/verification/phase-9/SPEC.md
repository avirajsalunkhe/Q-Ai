<!-- Requirement source for Phase 9: RECONSTRUCTED. The owner's original Phase 9 prompt was pasted mid-turn and is no
     longer stored verbatim; this is the structured summary recorded in the session at the time (2026-12-11).
     Requirements traced from it may be less specific than the original wording. -->

**Phase 9 spec** (Intelligent Maintenance and Change Detection):
1. Change detection between explorations: canonical module IDs, content hashes, DOM structure, semantic attributes, navigation, API routes and schemas, business rules, form validation, permissions, visual baselines. Ignore dynamic values.
2. Classification: new, modified, removed, locator, API contract, business rule, permission, visual, integration, uncertain, or no change. Missing evidence is not removal; verify deletions against successful exploration, auth, permissions and availability.
3. Selective regeneration via the traceability graph. Preserve API scripts when only the UI changed. If nothing changed, skip generation. Preserve stable IDs and unaffected files.
4. Module ownership maintenance: parent discovered after child, subsection posing as a module, rename, move, duplicate route aliases, conflicting names. Keep test history; update manifests.
5. Locator recovery: candidates from evidence, semantic equivalence, proposed repair, validation, preserve the original. Never weaken assertions. Auto-publish only policy-approved, high-confidence repairs.
6. AI failure analysis: classify the cause (application defect, automation defect, locator, environment, auth, test data, infrastructure, flaky, unknown) with evidence and confidence. Never present an inference as confirmed.
7. Flaky management: history tracking, quarantine, investigation, controlled retries, restoration. No auto-disable.
8. Repository reconciliation: filesystem vs DB vs metadata vs manifests vs artifacts. Detect missing, modified, orphaned and invalid-hash items. Recover from validated manifests and restore from trusted versions. Never blindly recreate or delete history. Quarantine conflicts and keep audit records.
9. Optional Git integration: controlled commits, branches, summaries, PR-ready changes. No push to protected branches, no overwriting manual changes. Rollback to validated versions.
10. Acceptance:
    - Unchanged re-exploration creates no duplicate files.
    - Category-specific changes update only the affected scripts.
    - Parent/child corrections preserve test identity.
    - Missing evidence causes no deletion.
    - Locator repair doesn't weaken assertions.
    - Repository inconsistencies are detected and handled.
    - Rollback restores a valid version.
    - Docs and Phase 10 handoff are updated.
