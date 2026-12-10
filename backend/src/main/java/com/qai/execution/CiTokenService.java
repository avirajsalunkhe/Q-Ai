package com.qai.execution;

import com.qai.audit.AuditService;
import com.qai.audit.AuditService.Actor;
import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import com.qai.common.ids.Ids;
import com.qai.common.security.Permission;
import com.qai.common.security.ProjectAccess;
import com.qai.common.security.QaiPrincipal;
import com.qai.common.security.SecureTokens;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Project CI tokens: a CI/CD pipeline starts and reads executions of one project with {@code X-Qai-Ci-Token}. Only
 * the SHA-256 of the 256-bit token is stored; the value is shown once at creation. Tokens are revocable, may expire,
 * and can do nothing but start and read executions. Managing them needs project.update.
 */
@Service
public class CiTokenService {

    static final String PREFIX = "qci_";
    static final int MAX_TOKENS = 50;

    /** contract: CiTokenView */
    public record CiTokenView(
        UUID id,
        String name,
        String prefix,
        String createdBy,
        Instant createdAt,
        Instant lastUsedAt,
        Instant expiresAt,
        Instant revokedAt
    ) {}

    public record CreateRequest(String name, Integer expiresInDays) {}

    /** The created token; {@code token} is never retrievable again. */
    public record Created(CiTokenView view, String token) {}

    /** A valid token: the project it belongs to. */
    public record CiCaller(UUID tokenId, UUID projectId) {
        public Actor actor() {
            return Actor.system("ci:" + tokenId);
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final ProjectAccess access;
    private final AuditService audit;
    private final ExecutionStore store;

    public CiTokenService(
        NamedParameterJdbcTemplate jdbc,
        ProjectAccess access,
        AuditService audit,
        ExecutionStore store
    ) {
        this.jdbc = jdbc;
        this.access = access;
        this.audit = audit;
        this.store = store;
    }

    @Transactional(readOnly = true)
    public List<CiTokenView> list(UUID projectId) {
        access.require(projectId, Permission.PROJECT_UPDATE);
        return jdbc.query(
            "SELECT id, name, prefix, created_by, created_at, last_used_at, expires_at, revoked_at FROM ci_tokens " +
                "WHERE project_id = :p ORDER BY created_at DESC",
            new MapSqlParameterSource("p", projectId.toString()),
            (rs, i) ->
                new CiTokenView(
                    UUID.fromString(rs.getString("id")),
                    rs.getString("name"),
                    rs.getString("prefix"),
                    rs.getString("created_by"),
                    ExecutionStore.instant(rs.getTimestamp("created_at")),
                    ExecutionStore.instant(rs.getTimestamp("last_used_at")),
                    ExecutionStore.instant(rs.getTimestamp("expires_at")),
                    ExecutionStore.instant(rs.getTimestamp("revoked_at"))
                )
        );
    }

    @Transactional
    public Created create(UUID projectId, CreateRequest in) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.PROJECT_UPDATE
        );
        String name = in == null || in.name() == null ? "" : in.name().trim();
        if (name.isEmpty() || name.length() > 100) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "name is required (at most 100 characters)"
        );
        Integer days = in.expiresInDays();
        if (days != null && (days < 1 || days > 730)) throw new QaiException(
            ErrorCode.VALIDATION_FAILED,
            "expiresInDays must be between 1 and 730"
        );
        Long active = jdbc.queryForObject(
            "SELECT COUNT(*) FROM ci_tokens WHERE project_id = :p AND revoked_at IS NULL",
            new MapSqlParameterSource("p", projectId.toString()),
            Long.class
        );
        if (active != null && active >= MAX_TOKENS) throw new QaiException(
            ErrorCode.CONFLICT,
            "A project can have at most " + MAX_TOKENS + " active CI tokens"
        );
        String token = PREFIX + SecureTokens.generate();
        UUID id = Ids.newId();
        Instant now = store.instantNow();
        Instant expires = days == null ? null : now.plus(Duration.ofDays(days));
        try {
            jdbc.update(
                "INSERT INTO ci_tokens (id, project_id, name, prefix, token_sha256, created_by, created_at, expires_at) VALUES " +
                    "(:id, :p, :n, :pre, :h, :by, :now, :exp)",
                new MapSqlParameterSource("id", id.toString())
                    .addValue("p", projectId.toString())
                    .addValue("n", name)
                    .addValue("pre", token.substring(0, 12))
                    .addValue("h", SecureTokens.sha256Hex(token))
                    .addValue("by", user.userId().toString())
                    .addValue("now", Timestamp.from(now))
                    .addValue(
                        "exp",
                        expires == null ? null : Timestamp.from(expires)
                    )
            );
        } catch (DuplicateKeyException e) {
            throw new QaiException(
                ErrorCode.CONFLICT,
                "A CI token named '" + name + "' already exists"
            );
        }
        audit.record(
            Actor.user(user.userId()),
            "ci_token.create",
            "ci_token",
            id.toString(),
            projectId,
            AuditService.Outcome.SUCCESS,
            Map.of("name", name)
        );
        return new Created(
            new CiTokenView(
                id,
                name,
                token.substring(0, 12),
                user.userId().toString(),
                now,
                null,
                expires,
                null
            ),
            token
        );
    }

    @Transactional
    public void revoke(UUID projectId, UUID tokenId) {
        QaiPrincipal user = access.require(
            projectId,
            Permission.PROJECT_UPDATE
        );
        int n = jdbc.update(
            "UPDATE ci_tokens SET revoked_at = COALESCE(revoked_at, :now) WHERE project_id = :p AND id = :id",
            new MapSqlParameterSource("p", projectId.toString())
                .addValue("id", tokenId.toString())
                .addValue("now", store.now())
        );
        if (n == 0) throw QaiException.notFound("CI token", tokenId);
        audit.record(
            Actor.user(user.userId()),
            "ci_token.revoke",
            "ci_token",
            tokenId.toString(),
            projectId,
            AuditService.Outcome.SUCCESS,
            Map.of()
        );
    }

    /** Resolves a presented token; 401 for missing, unknown, revoked or expired tokens (indistinguishably). */
    @Transactional
    public CiCaller authenticate(String token) {
        if (
            token == null || !token.startsWith(PREFIX) || token.length() > 100
        ) throw unauthenticated();
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, project_id FROM ci_tokens WHERE token_sha256 = :h AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > :now)",
            new MapSqlParameterSource("h", SecureTokens.sha256Hex(token)).addValue("now", store.now())
        );
        if (rows.isEmpty()) throw unauthenticated();
        Map<String, Object> row = rows.get(0);
        UUID id = UUID.fromString(String.valueOf(row.get("id")));
        jdbc.update(
            "UPDATE ci_tokens SET last_used_at = :now WHERE id = :id",
            new MapSqlParameterSource("id", id.toString()).addValue(
                "now",
                store.now()
            )
        );
        return new CiCaller(
            id,
            UUID.fromString(String.valueOf(row.get("project_id")))
        );
    }

    private static QaiException unauthenticated() {
        return new QaiException(
            ErrorCode.UNAUTHENTICATED,
            "A valid X-Qai-Ci-Token is required"
        );
    }
}
