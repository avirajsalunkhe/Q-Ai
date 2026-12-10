/**
 * Module {@code projects}: Projects (the tenant/isolation boundary) and project membership.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> projects, project_members.
 *
 * <p><b>May depend on:</b> common, configuration, users, authorization, audit, events. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.projects;
