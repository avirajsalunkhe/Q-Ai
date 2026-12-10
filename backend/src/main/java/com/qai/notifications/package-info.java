/**
 * Module {@code notifications}: in-app notifications and signed webhook deliveries driven by the project event log,
 * plus CI run callbacks.
 *
 * <p><b>Status:</b> implemented in Phase 10 (e-mail delivery is pending approval of the mail dependency).
 *
 * <p><b>Owns tables:</b> notification_channels, notification_deliveries, notifications, notification_reads,
 * notification_cursors, ci_callbacks.
 *
 * <p><b>May depend on:</b> common, configuration, users, events, audit, credentials, environments. Must not be depended
 * on through its {@code domain}, {@code internal} or {@code web} subpackages. Rules are enforced by
 * ModuleBoundariesTest.
 */
package com.qai.notifications;
