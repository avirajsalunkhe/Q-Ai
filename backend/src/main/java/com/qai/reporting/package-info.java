/**
 * Module {@code reporting}: Run reports and exports rendered from execution results.
 *
 * <p><b>Status:</b> boundary only (Phase 1). Implementation arrives in a later phase; see docs/PHASE_HANDOFF.md.
 *
 * <p><b>Owns tables:</b> (reads execution data; writes REPORTS storage).
 *
 * <p><b>May depend on:</b> common, configuration, execution, artifacts, events. Must not be depended on through its {@code domain}, {@code internal} or
 * {@code web} subpackages. Rules are enforced by ModuleBoundariesTest.
 */
package com.qai.reporting;
