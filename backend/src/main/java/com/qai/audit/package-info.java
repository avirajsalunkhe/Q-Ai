/**
 * Module {@code audit}: append-only audit trail of security-relevant actions ({@code audit_logs}).
 * {@link com.qai.audit.AuditService} writes in the caller's transaction so the audit record commits with the
 * change it describes. Records never contain secrets.
 *
 * <p>Rules: may depend on {@code common}, {@code configuration}. {@code domain} is private to this module.
 */
package com.qai.audit;
