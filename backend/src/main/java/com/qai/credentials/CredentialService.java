package com.qai.credentials;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.audit.AuditService.Outcome;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.credentials.CredentialViews.CredentialView;
import com.qai.credentials.CredentialViews.RevealedSecret;
import com.qai.credentials.domain.AuthProfileEntity;
import com.qai.credentials.domain.AuthProfileRepository;
import com.qai.credentials.domain.CredentialEntity;
import com.qai.credentials.domain.CredentialRepository;
import com.qai.credentials.internal.EnvelopeCipher;
import com.qai.environments.EnvironmentService;
import com.qai.orchestration.JobService;
import com.qai.orchestration.api.JobState;
import com.qai.orchestration.api.JobView;
import com.qai.projects.ProjectService;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Credential vault. Secrets are write-only through the public API: they are accepted on create/rotate and never
 * returned, only a masked display. Plaintext leaves the vault solely through {@link #revealForJob}, for a worker
 * that holds the lease of a running job of the same project; every reveal (allowed or refused) is audited.
 */
@Service
public class CredentialService {

    public static final Set<String> KINDS = Set.of(
        "USERNAME_PASSWORD",
        "API_KEY",
        "API_TOKEN",
        "OAUTH_CLIENT",
        "STORAGE_STATE",
        "SERVICE_CREDENTIAL",
        "TOTP_SEED"
    );
    private static final Set<String> HINTED_KINDS = Set.of(
        "API_KEY",
        "API_TOKEN",
        "SERVICE_CREDENTIAL"
    );
    /** Ciphertext column is VARBINARY(16384); format + IV + tag take 29 bytes. */
    public static final int MAX_SECRET_BYTES = 16_000;
    /** Captured browser sessions (cookies + local storage of the application's origins) are larger. */
    public static final int MAX_STORAGE_STATE_BYTES = 262_144;
    private static final String RESOURCE = "CREDENTIAL";

    public record CredentialInput(
        String name,
        String kind,
        String provider,
        String username,
        UUID environmentId,
        String secret
    ) {
        @Override
        public String toString() {
            return "CredentialInput[name=" + name + ", kind=" + kind + "]"; // never print the secret
        }
    }

    private final CredentialRepository credentials;
    private final AuthProfileRepository profiles;
    private final ProjectService projects;
    private final EnvironmentService environments;
    private final JobService jobs;
    private final EnvelopeCipher cipher;
    private final AuditService audit;
    private final Clock clock;

    public CredentialService(
        CredentialRepository credentials,
        AuthProfileRepository profiles,
        ProjectService projects,
        EnvironmentService environments,
        JobService jobs,
        EnvelopeCipher cipher,
        AuditService audit,
        Clock clock
    ) {
        this.credentials = credentials;
        this.profiles = profiles;
        this.projects = projects;
        this.environments = environments;
        this.jobs = jobs;
        this.cipher = cipher;
        this.audit = audit;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<CredentialView> list(UUID projectId) {
        return credentials
            .findTop500ByProjectIdOrderByName(projectId)
            .stream()
            .map(CredentialService::view)
            .toList();
    }

    @Transactional(readOnly = true)
    public CredentialView get(UUID projectId, UUID credentialId) {
        return view(load(projectId, credentialId));
    }

    /** Kind of an active credential of the project (for auth-profile compatibility checks); 404 otherwise. */
    @Transactional(readOnly = true)
    public String activeKind(UUID projectId, UUID credentialId) {
        CredentialEntity c = load(projectId, credentialId);
        if (!c.isActive()) {
            throw new QaiException(ErrorCode.CONFLICT, "Credential is revoked");
        }
        return c.getKind();
    }

    @Transactional
    public CredentialView create(
        UUID projectId,
        CredentialInput in,
        UUID actor
    ) {
        projects.requireActive(projectId);
        String name = requireName(in.name());
        String kind = kind(in.kind());
        if (credentials.existsByProjectIdAndName(projectId, name)) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "A credential named '" + name + "' already exists"
            );
        }
        Instant now = now();
        CredentialEntity c = new CredentialEntity(
            Ids.newId(),
            projectId,
            kind,
            actor,
            now
        );
        c.setName(name);
        applyMetadata(c, in);
        seal(c, in.secret(), now, false);
        credentials.saveAndFlush(c);
        audit.record(
            Actor.user(actor),
            "credential.create",
            RESOURCE,
            c.getId().toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("kind", kind)
        );
        return view(c);
    }

    /** Metadata only (name, environment, provider, username); the secret changes through {@link #rotate}. */
    @Transactional
    public CredentialView update(
        UUID projectId,
        UUID credentialId,
        CredentialInput in,
        UUID actor
    ) {
        projects.requireActive(projectId);
        CredentialEntity c = load(projectId, credentialId);
        requireActiveCredential(c);
        if (in.secret() != null) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Use the rotate operation to change the secret"
            );
        }
        if (in.kind() != null && !kind(in.kind()).equals(c.getKind())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "The credential kind cannot be changed"
            );
        }
        if (in.name() != null) {
            String name = requireName(in.name());
            if (
                !name.equals(c.getName()) &&
                credentials.existsByProjectIdAndName(projectId, name)
            ) {
                throw new QaiException(
                    ErrorCode.CONFLICT,
                    "A credential named '" + name + "' already exists"
                );
            }
            c.setName(name);
        }
        applyMetadata(c, in);
        c.touch(now());
        credentials.flush();
        audit.record(
            Actor.user(actor),
            "credential.update",
            RESOURCE,
            credentialId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of()
        );
        return view(c);
    }

    @Transactional
    public CredentialView rotate(
        UUID projectId,
        UUID credentialId,
        String newSecret,
        UUID actor
    ) {
        projects.requireActive(projectId);
        CredentialEntity c = load(projectId, credentialId);
        requireActiveCredential(c);
        seal(c, newSecret, now(), true);
        credentials.flush();
        audit.record(
            Actor.user(actor),
            "credential.rotate",
            RESOURCE,
            credentialId.toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of("secretVersion", c.getSecretVersion())
        );
        return view(c);
    }

    /** Irreversible: a revoked credential can no longer be revealed or rotated. Idempotent. */
    @Transactional
    public CredentialView revoke(
        UUID projectId,
        UUID credentialId,
        UUID actor
    ) {
        CredentialEntity c = load(projectId, credentialId);
        if (c.isActive()) {
            c.revoke(now());
            credentials.flush();
            audit.record(
                Actor.user(actor),
                "credential.revoke",
                RESOURCE,
                credentialId.toString(),
                projectId,
                Outcome.SUCCESS,
                Map.of()
            );
        }
        return view(c);
    }

    /**
     * Decrypts a secret for a worker. Allowed only when the job belongs to the same project, is RUNNING and its
     * lease is held (unexpired) by the calling worker, and the credential is active.
     */
    @Transactional
    public RevealedSecret revealForJob(
        UUID projectId,
        UUID credentialId,
        UUID jobId,
        String workerId,
        String purpose
    ) {
        Actor actor = Actor.worker(workerId);
        Map<String, Object> details = Map.of(
            "jobId",
            jobId.toString(),
            "purpose",
            purpose == null ? "" : purpose
        );
        JobView job;
        try {
            job = jobs.get(jobId);
        } catch (QaiException e) {
            deny(actor, credentialId, projectId, details, "job_not_found");
            throw QaiException.notFound("Credential", credentialId);
        }
        boolean leaseHeld =
            job.state() == JobState.RUNNING &&
            workerId.equals(job.leaseOwner()) &&
            job.leaseExpiresAt() != null &&
            job.leaseExpiresAt().isAfter(clock.instant());
        if (!projectId.equals(job.projectId()) || !leaseHeld) {
            deny(
                actor,
                credentialId,
                projectId,
                details,
                "job_not_leased_by_worker"
            );
            throw new QaiException(
                ErrorCode.FORBIDDEN,
                "Secrets are only released to the worker holding a running job's lease"
            );
        }
        CredentialEntity c = credentials
            .findByIdAndProjectId(credentialId, projectId)
            .orElse(null);
        if (c == null || !c.isActive()) {
            deny(
                actor,
                credentialId,
                projectId,
                details,
                c == null ? "not_found" : "revoked"
            );
            throw c == null
                ? QaiException.notFound("Credential", credentialId)
                : new QaiException(ErrorCode.CONFLICT, "Credential is revoked");
        }
        byte[] plain = cipher.open(
            c.getSecretCiphertext(),
            c.getDataKeyCiphertext(),
            c.getEncryptionKeyId(),
            aad(c)
        );
        try {
            audit.record(
                actor,
                "credential.reveal",
                RESOURCE,
                credentialId.toString(),
                projectId,
                Outcome.SUCCESS,
                details
            );
            return new RevealedSecret(
                c.getId(),
                c.getKind(),
                c.getUsername(),
                new String(plain, StandardCharsets.UTF_8),
                c.getSecretVersion()
            );
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    /** Profile kinds whose sessions may be captured after an authorized person signed in. */
    private static final Set<String> SESSION_PROFILE_KINDS = Set.of(
        "MANUAL_BROWSER",
        "STORAGE_STATE"
    );

    /**
     * Stores a Playwright storage state captured by a worker after an authorized person completed a manual sign-in
     * ({@code completedBy}): rotates the profile's active STORAGE_STATE credential, or creates one and links it to
     * the profile. Same lease rule as {@link #revealForJob}; the secret is never returned or logged.
     */
    @Transactional
    public UUID storeSessionForJob(
        UUID projectId,
        UUID profileId,
        UUID jobId,
        String workerId,
        UUID completedBy,
        String storageState
    ) {
        Actor actor = Actor.worker(workerId);
        Map<String, Object> details = Map.of(
            "jobId",
            jobId.toString(),
            "authProfileId",
            profileId.toString()
        );
        JobView job;
        try {
            job = jobs.get(jobId);
        } catch (QaiException e) {
            deny(actor, profileId, projectId, details, "job_not_found");
            throw new QaiException(ErrorCode.FORBIDDEN, "Job not found");
        }
        boolean leaseHeld =
            job.state() == JobState.RUNNING &&
            workerId.equals(job.leaseOwner()) &&
            job.leaseExpiresAt() != null &&
            job.leaseExpiresAt().isAfter(clock.instant());
        if (!projectId.equals(job.projectId()) || !leaseHeld) {
            deny(actor, profileId, projectId, details, "job_not_leased_by_worker");
            throw new QaiException(
                ErrorCode.FORBIDDEN,
                "Sessions are only accepted from the worker holding a running job's lease"
            );
        }
        AuthProfileEntity profile = profiles
            .findByIdAndProjectId(profileId, projectId)
            .orElseThrow(() -> QaiException.notFound("Auth profile", profileId));
        if (!SESSION_PROFILE_KINDS.contains(profile.getKind())) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Sessions are only stored for MANUAL_BROWSER and STORAGE_STATE profiles"
            );
        }
        Instant now = now();
        CredentialEntity c = profile.getCredentialId() == null
            ? null
            : credentials
                  .findByIdAndProjectId(profile.getCredentialId(), projectId)
                  .filter(
                      x -> x.isActive() && "STORAGE_STATE".equals(x.getKind())
                  )
                  .orElse(null);
        boolean created = c == null;
        if (created) {
            c = new CredentialEntity(
                Ids.newId(),
                projectId,
                "STORAGE_STATE",
                completedBy,
                now
            );
            c.setName(uniqueName(projectId, profile.getName() + " session"));
            c.setEnvironmentId(profile.getEnvironmentId());
            seal(c, storageState, now, false);
            credentials.saveAndFlush(c);
            profile.setCredentialId(c.getId());
            profile.touch(now);
            profiles.saveAndFlush(profile);
        } else {
            seal(c, storageState, now, true);
            credentials.flush();
        }
        audit.record(
            actor,
            "credential.session_captured",
            RESOURCE,
            c.getId().toString(),
            projectId,
            Outcome.SUCCESS,
            Map.of(
                "jobId",
                jobId.toString(),
                "authProfileId",
                profileId.toString(),
                "created",
                created,
                "secretVersion",
                c.getSecretVersion()
            )
        );
        return c.getId();
    }

    private String uniqueName(UUID projectId, String base) {
        String name = base.length() > 180 ? base.substring(0, 180) : base;
        String candidate = name;
        for (int i = 2; credentials.existsByProjectIdAndName(projectId, candidate); i++) {
            candidate = name + " " + i;
        }
        return candidate;
    }

    private void deny(
        Actor actor,
        UUID credentialId,
        UUID projectId,
        Map<String, Object> details,
        String reason
    ) {
        Map<String, Object> d = new java.util.HashMap<>(details);
        d.put("reason", reason);
        audit.recordIndependently(
            actor,
            "credential.reveal",
            RESOURCE,
            credentialId.toString(),
            projectId,
            Outcome.DENIED,
            d
        );
    }

    private void applyMetadata(CredentialEntity c, CredentialInput in) {
        if (in.environmentId() != null) {
            if (!environments.exists(c.getProjectId(), in.environmentId())) {
                throw QaiException.notFound("Environment", in.environmentId());
            }
            c.setEnvironmentId(in.environmentId());
        }
        if (in.provider() != null) {
            c.setProvider(blankToNull(in.provider(), 64, "provider"));
        }
        if (in.username() != null) {
            c.setUsername(blankToNull(in.username(), 320, "username"));
        }
    }

    private void seal(
        CredentialEntity c,
        String secret,
        Instant now,
        boolean rotation
    ) {
        if (secret == null || secret.isEmpty()) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "secret is required"
            );
        }
        byte[] plain = secret.getBytes(StandardCharsets.UTF_8);
        try {
            int limit = "STORAGE_STATE".equals(c.getKind()) ? MAX_STORAGE_STATE_BYTES : MAX_SECRET_BYTES;
            if (plain.length > limit) {
                throw new QaiException(
                    ErrorCode.VALIDATION_FAILED,
                    "secret must be at most " + limit + " bytes"
                );
            }
            c.nextSecretVersion();
            EnvelopeCipher.Sealed sealed = cipher.seal(plain, aad(c));
            c.storeSecret(
                sealed.secretCiphertext(),
                sealed.wrappedDataKey(),
                sealed.keyId(),
                hint(c.getKind(), secret),
                now,
                rotation
            );
        } finally {
            Arrays.fill(plain, (byte) 0);
        }
    }

    /** Binds ciphertext to its project, credential and secret version. */
    static String aad(CredentialEntity c) {
        return (
            "qai:credential:v1:" +
            c.getProjectId() +
            ":" +
            c.getId() +
            ":" +
            c.getSecretVersion()
        );
    }

    /** Last four characters, only for long token-like secrets (never for passwords, seeds or storage states). */
    static String hint(String kind, String secret) {
        if (!HINTED_KINDS.contains(kind) || secret.length() < 16) {
            return null;
        }
        return secret.substring(secret.length() - 4);
    }

    static String mask(String hint) {
        return hint == null ? "••••••••" : "••••••••" + hint;
    }

    private static void requireActiveCredential(CredentialEntity c) {
        if (!c.isActive()) {
            throw new QaiException(ErrorCode.CONFLICT, "Credential is revoked");
        }
    }

    private static String requireName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() || n.length() > 200) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "name must be 1-200 characters"
            );
        }
        return n;
    }

    private static String blankToNull(String value, int max, String field) {
        String v = value.trim();
        if (v.length() > max) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                field + " must be at most " + max + " characters"
            );
        }
        return v.isEmpty() ? null : v;
    }

    private static String kind(String kind) {
        String k = kind == null ? "" : kind.trim().toUpperCase(Locale.ROOT);
        if (!KINDS.contains(k)) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "kind must be one of " + KINDS
            );
        }
        return k;
    }

    private CredentialEntity load(UUID projectId, UUID credentialId) {
        return credentials
            .findByIdAndProjectId(credentialId, projectId)
            .orElseThrow(() ->
                QaiException.notFound("Credential", credentialId)
            );
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static CredentialView view(CredentialEntity c) {
        return new CredentialView(
            c.getId(),
            c.getProjectId(),
            c.getEnvironmentId(),
            c.getName(),
            c.getKind(),
            c.getProvider(),
            c.getUsername(),
            mask(c.getSecretHint()),
            c.getSecretVersion(),
            c.getStatus(),
            c.getEncryptionKeyId(),
            c.getCreatedAt(),
            c.getUpdatedAt(),
            c.getRotatedAt(),
            c.getRevokedAt()
        );
    }
}
