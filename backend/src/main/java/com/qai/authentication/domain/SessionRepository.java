package com.qai.authentication.domain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Tables user_sessions and refresh_tokens. Token values are never stored, only SHA-256 hashes. */
@Repository
public class SessionRepository {

    public record SessionRow(
        UUID id,
        UUID userId,
        Instant createdAt,
        Instant lastRefreshedAt,
        Instant idleExpiresAt,
        Instant absoluteExpiresAt,
        Instant revokedAt,
        String clientIp,
        String userAgent
    ) {
        public boolean activeAt(Instant now) {
            return (
                revokedAt == null &&
                idleExpiresAt.isAfter(now) &&
                absoluteExpiresAt.isAfter(now)
            );
        }
    }

    public record RefreshRow(
        UUID id,
        UUID sessionId,
        Instant expiresAt,
        Instant usedAt
    ) {}

    private static final String SESSION_COLUMNS =
        "id, user_id, created_at, last_refreshed_at, idle_expires_at, absolute_expires_at, revoked_at, client_ip, user_agent";

    private final NamedParameterJdbcTemplate jdbc;

    public SessionRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insertSession(SessionRow s) {
        jdbc.update(
            "INSERT INTO user_sessions (" +
                SESSION_COLUMNS +
                ") VALUES (:id, :user, :created, :refreshed, :idle, :absolute, NULL, :ip, :ua)",
            new MapSqlParameterSource()
                .addValue("id", s.id().toString())
                .addValue("user", s.userId().toString())
                .addValue("created", ts(s.createdAt()))
                .addValue("refreshed", ts(s.lastRefreshedAt()))
                .addValue("idle", ts(s.idleExpiresAt()))
                .addValue("absolute", ts(s.absoluteExpiresAt()))
                .addValue("ip", s.clientIp())
                .addValue("ua", s.userAgent())
        );
    }

    /** True if the session exists, belongs to the user, is not revoked and has not expired. Hot path: PK lookup. */
    public boolean isActive(UUID sessionId, UUID userId, Instant now) {
        Integer n = jdbc.queryForObject(
            "SELECT COUNT(*) FROM user_sessions WHERE id = :id AND user_id = :user AND revoked_at IS NULL " +
                "AND idle_expires_at > :now AND absolute_expires_at > :now",
            new MapSqlParameterSource()
                .addValue("id", sessionId.toString())
                .addValue("user", userId.toString())
                .addValue("now", ts(now)),
            Integer.class
        );
        return n != null && n > 0;
    }

    public Optional<SessionRow> findSessionForUpdate(UUID sessionId) {
        return jdbc
            .query(
                "SELECT " +
                    SESSION_COLUMNS +
                    " FROM user_sessions WHERE id = :id FOR UPDATE",
                Map.of("id", sessionId.toString()),
                (rs, i) -> session(rs)
            )
            .stream()
            .findFirst();
    }

    public List<SessionRow> activeSessions(UUID userId, Instant now) {
        return jdbc.query(
            "SELECT " +
                SESSION_COLUMNS +
                " FROM user_sessions WHERE user_id = :user AND revoked_at IS NULL " +
                "AND idle_expires_at > :now AND absolute_expires_at > :now ORDER BY created_at DESC LIMIT 200",
            new MapSqlParameterSource()
                .addValue("user", userId.toString())
                .addValue("now", ts(now)),
            (rs, i) -> session(rs)
        );
    }

    public void touch(UUID sessionId, Instant now, Instant idleExpiresAt) {
        jdbc.update(
            "UPDATE user_sessions SET last_refreshed_at = :now, idle_expires_at = :idle WHERE id = :id",
            new MapSqlParameterSource()
                .addValue("id", sessionId.toString())
                .addValue("now", ts(now))
                .addValue("idle", ts(idleExpiresAt))
        );
    }

    public int revoke(UUID sessionId, String reason, Instant now) {
        return jdbc.update(
            "UPDATE user_sessions SET revoked_at = :now, revoked_reason = :reason WHERE id = :id AND revoked_at IS NULL",
            new MapSqlParameterSource()
                .addValue("id", sessionId.toString())
                .addValue("reason", reason)
                .addValue("now", ts(now))
        );
    }

    /** Revokes all open sessions of a user except {@code keep} (nullable). */
    public int revokeAllForUser(
        UUID userId,
        UUID keep,
        String reason,
        Instant now
    ) {
        return jdbc.update(
            "UPDATE user_sessions SET revoked_at = :now, revoked_reason = :reason " +
                "WHERE user_id = :user AND revoked_at IS NULL AND (:keep IS NULL OR id <> :keep)",
            new MapSqlParameterSource()
                .addValue("user", userId.toString())
                .addValue("keep", keep == null ? null : keep.toString())
                .addValue("reason", reason)
                .addValue("now", ts(now))
        );
    }

    public void insertRefreshToken(
        UUID id,
        UUID sessionId,
        String tokenHash,
        Instant now,
        Instant expiresAt
    ) {
        jdbc.update(
            "INSERT INTO refresh_tokens (id, session_id, token_hash, created_at, expires_at) " +
                "VALUES (:id, :session, :hash, :now, :expires)",
            new MapSqlParameterSource()
                .addValue("id", id.toString())
                .addValue("session", sessionId.toString())
                .addValue("hash", tokenHash)
                .addValue("now", ts(now))
                .addValue("expires", ts(expiresAt))
        );
    }

    public Optional<RefreshRow> findRefreshForUpdate(String tokenHash) {
        return jdbc
            .query(
                "SELECT id, session_id, expires_at, used_at FROM refresh_tokens WHERE token_hash = :hash FOR UPDATE",
                Map.of("hash", tokenHash),
                (rs, i) ->
                    new RefreshRow(
                        UUID.fromString(rs.getString(1)),
                        UUID.fromString(rs.getString(2)),
                        instant(rs, 3),
                        instant(rs, 4)
                    )
            )
            .stream()
            .findFirst();
    }

    public void markRefreshUsed(UUID tokenId, UUID replacedBy, Instant now) {
        jdbc.update(
            "UPDATE refresh_tokens SET used_at = :now, replaced_by = :next WHERE id = :id",
            new MapSqlParameterSource()
                .addValue("id", tokenId.toString())
                .addValue(
                    "next",
                    replacedBy == null ? null : replacedBy.toString()
                )
                .addValue("now", ts(now))
        );
    }

    /** Housekeeping: deletes sessions (and, by cascade, their tokens) that ended before {@code cutoff}. */
    public int deleteEndedBefore(Instant cutoff, int limit) {
        return jdbc.update(
            "DELETE FROM user_sessions WHERE (revoked_at IS NOT NULL AND revoked_at < :cutoff) " +
                "OR absolute_expires_at < :cutoff LIMIT " +
                Math.max(1, Math.min(limit, 10_000)),
            Map.of("cutoff", ts(cutoff))
        );
    }

    private static SessionRow session(ResultSet rs) throws SQLException {
        return new SessionRow(
            UUID.fromString(rs.getString("id")),
            UUID.fromString(rs.getString("user_id")),
            instant(rs, "created_at"),
            instant(rs, "last_refreshed_at"),
            instant(rs, "idle_expires_at"),
            instant(rs, "absolute_expires_at"),
            instant(rs, "revoked_at"),
            rs.getString("client_ip"),
            rs.getString("user_agent")
        );
    }

    private static Instant instant(
        ResultSet rs,
        String column
    ) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static Instant instant(
        ResultSet rs,
        int column
    ) throws SQLException {
        Timestamp t = rs.getTimestamp(column);
        return t == null ? null : t.toInstant();
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }
}
