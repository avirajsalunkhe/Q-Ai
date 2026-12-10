package com.qai.ai;

import com.qai.common.error.ErrorCode;
import com.qai.common.error.QaiException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Project-scoped cache of validated structured AI outputs keyed by a SHA-256 the AI engine computes over provider,
 * model, prompt and output schema. Entries never cross projects and expire (bounded TTL). Only outputs that passed
 * schema validation are stored by the engine.
 */
@Service
public class AiResponseCacheService {

    public static final int MAX_RESPONSE_BYTES = 512 * 1024;
    public static final Duration MAX_TTL = Duration.ofDays(7);
    private static final Pattern KEY = Pattern.compile("^[0-9a-f]{64}$");

    public record CachedResponse(
        String provider,
        String model,
        String response,
        long inputTokens,
        long outputTokens,
        Instant createdAt
    ) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final Clock clock;

    public AiResponseCacheService(
        NamedParameterJdbcTemplate jdbc,
        Clock clock
    ) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Optional<CachedResponse> get(UUID projectId, String key) {
        requireKey(key);
        return jdbc
            .query(
                "SELECT provider, model, CAST(response AS CHAR) response, input_tokens, output_tokens, created_at " +
                    "FROM ai_response_cache WHERE project_id = :p AND cache_key = :k AND expires_at > :now",
                new MapSqlParameterSource()
                    .addValue("p", projectId.toString())
                    .addValue("k", key)
                    .addValue("now", Timestamp.from(clock.instant())),
                (rs, i) ->
                    new CachedResponse(
                        rs.getString("provider"),
                        rs.getString("model"),
                        rs.getString("response"),
                        rs.getLong("input_tokens"),
                        rs.getLong("output_tokens"),
                        rs.getTimestamp("created_at").toInstant()
                    )
            )
            .stream()
            .findFirst();
    }

    /** Stores (or replaces) an entry; the response must be a JSON document. Also purges a few expired entries. */
    @Transactional
    public void put(
        UUID projectId,
        String key,
        String provider,
        String model,
        String responseJson,
        long inputTokens,
        long outputTokens,
        Duration ttl
    ) {
        requireKey(key);
        if (
            responseJson == null ||
            responseJson.getBytes(StandardCharsets.UTF_8).length >
                MAX_RESPONSE_BYTES
        ) {
            throw new QaiException(
                ErrorCode.PAYLOAD_TOO_LARGE,
                "Cached responses are limited to " +
                    MAX_RESPONSE_BYTES +
                    " bytes"
            );
        }
        Duration bounded =
            ttl == null || ttl.isNegative() || ttl.isZero()
                ? Duration.ofHours(24)
                : ttl.compareTo(MAX_TTL) > 0
                  ? MAX_TTL
                  : ttl;
        Instant now = clock.instant();
        MapSqlParameterSource p = new MapSqlParameterSource()
            .addValue("p", projectId.toString())
            .addValue("k", key)
            .addValue("provider", provider)
            .addValue("model", model)
            .addValue("response", responseJson)
            .addValue("in", Math.max(0, inputTokens))
            .addValue("out", Math.max(0, outputTokens))
            .addValue("now", Timestamp.from(now))
            .addValue("exp", Timestamp.from(now.plus(bounded)));
        jdbc.update(
            "INSERT INTO ai_response_cache (project_id, cache_key, provider, model, response, input_tokens, output_tokens, created_at, expires_at) " +
                "VALUES (:p, :k, :provider, :model, CAST(:response AS JSON), :in, :out, :now, :exp) " +
                "ON DUPLICATE KEY UPDATE provider = VALUES(provider), model = VALUES(model), response = VALUES(response), " +
                "input_tokens = VALUES(input_tokens), output_tokens = VALUES(output_tokens), created_at = VALUES(created_at), " +
                "expires_at = VALUES(expires_at)",
            p
        );
        jdbc.update(
            "DELETE FROM ai_response_cache WHERE expires_at < :now LIMIT 100",
            p
        );
    }

    private static void requireKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new QaiException(
                ErrorCode.VALIDATION_FAILED,
                "Cache key must be a lowercase SHA-256 hex digest"
            );
        }
    }
}
