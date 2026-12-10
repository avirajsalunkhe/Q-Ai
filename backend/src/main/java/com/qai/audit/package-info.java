/**
 * Module {@code audit}: append-only audit trail of security-relevant actions ({@code audit_logs}).
 * {@link com.qai.audit.AuditService#record} writes in the caller's transaction so the audit record commits with
 * the change it describes; {@code recordIndependently} is for denials/failures that are about to roll back.
 * The project audit trail is readable with {@code audit.read}. Records never contain secrets.
 *
 * <p>Rules: may depend on {@code common}, {@code configuration}. {@code domain} and {@code web} are private to
 * this module.
 */
package com.qai.audit;
