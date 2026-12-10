/**
 * Module {@code artifacts}: file storage abstraction and (later) artifact metadata.
 *
 * <p>{@link com.qai.artifacts.storage.StorageService} is the only way any module reads or writes files. Locations
 * are (projectId, {@link com.qai.artifacts.storage.StorageArea}, validated relative key); the physical path is
 * derived internally and never accepted from users. Phase 1 ships the local filesystem implementation; an
 * S3-compatible implementation plugs in behind the same interface ({@code qai.storage.backend}).
 *
 * <p>Rules: may depend on {@code common}, {@code configuration}. {@code storage.local} is private to this module.
 */
package com.qai.artifacts;
