/**
 * Module {@code projects}: Projects (the isolation boundary): settings, allowed application domains, execution/generation policies, retention, AI limits, archive/restore. Membership is stored by authorization.
 *
 * <p><b>Status:</b> implemented in Phase 2; see docs/IMPLEMENTATION_STATUS.md.
 *
 * <p><b>Owns tables:</b> projects.
 *
 * <p><b>May depend on:</b> common, configuration, users, authorization, audit, events. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.projects;
